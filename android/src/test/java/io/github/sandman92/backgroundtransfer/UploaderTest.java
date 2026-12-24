package io.github.sandman92.backgroundtransfer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class UploaderTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final int MIB = 1024 * 1024;
    private ResumableServer server;

    @Before
    public void up() throws Exception {
        server = new ResumableServer(true);
    }

    @After
    public void down() {
        server.close();
        Http.stallMillis = 60_000;
    }

    private static Uploader uploader() {
        return new Uploader(3, 1);
    }

    /** Every progress report, in order. */
    static final class Reports extends Bytes.Recorder {

        final List<Long> seen = Collections.synchronizedList(new ArrayList<>());

        @Override
        public void onBytes(long bytes, long total) {
            seen.add(bytes);
            super.onBytes(bytes, total);
        }
    }

    // ---- One request ----

    private void sendsTheRestInOneRequest(int size, int held) throws Exception {
        byte[] data = Bytes.pattern(size);
        File f = Bytes.write(tmp.getRoot(), "v.mp4", data);
        server.hold(Arrays.copyOf(data, held));
        Bytes.Recorder p = new Bytes.Recorder();
        assertEquals(size, uploader().run(server.url(), f, null, p));
        assertArrayEquals(data, server.bytes());
        assertTrue(server.finalized);
        assertEquals(size, p.bytes);
        assertEquals(size, p.total);
        assertEquals(
            Arrays.asList("query null 0 auth=false", "upload, finalize " + held + " " + (size - held) + " auth=false"),
            server.log
        );
    }

    @Test
    public void aSessionHoldingNothingGetsTheWholeFileInOneRequest() throws Exception {
        sendsTheRestInOneRequest(3 * MIB + 1234, 0);
    }

    @Test
    public void aSessionHoldingSomeBytesGetsTheRestInOneRequestFromItsOffset() throws Exception {
        sendsTheRestInOneRequest(3 * MIB + 1234, 1_000_003);
    }

    @Test
    public void aSessionStillOpenWithEveryByteGetsAnEmptyFinalize() throws Exception {
        sendsTheRestInOneRequest(100_000, 100_000);
    }

    @Test
    public void anEmptyFileGetsAnEmptyFinalize() throws Exception {
        sendsTheRestInOneRequest(0, 0);
    }

    @Test
    public void passesTheCallersHeadersButNotTheirCommandOrOffset() throws Exception {
        File f = Bytes.write(tmp.getRoot(), "v.mp4", Bytes.pattern(10));
        Map<String, String> h = new HashMap<>();
        h.put("Authorization", "Bearer t");
        h.put("x-goog-upload-command", "upload");
        h.put("X-Goog-Upload-Offset", "5");
        uploader().run(server.url(), f, h, new Bytes.Recorder());
        // The query carries the caller's offset header as before; the server reads none from a query.
        assertEquals(Arrays.asList("query 5 0 auth=true", "upload, finalize 0 10 auth=true"), server.log);
        assertTrue(server.finalized);
    }

    // ---- A cut resumes ----

    /** The request is cut after {@code cutAt} body bytes and the session keeps {@code keep} of them. */
    private void aCutResumesFromWhatTheSessionKept(long keep, long expectHeld) throws Exception {
        byte[] data = Bytes.pattern(2 * MIB + 777);
        File f = Bytes.write(tmp.getRoot(), "v.mp4", data);
        server.cutCount.set(1);
        server.cutAfter = MIB + 4321;
        server.keepOfCut = keep;
        Reports p = new Reports();
        uploader().run(server.url(), f, null, p);
        assertArrayEquals(data, server.bytes());
        assertTrue(server.finalized);
        List<String> log = new ArrayList<>(server.log);
        assertEquals(
            Arrays.asList(
                "query null 0 auth=false",
                "upload, finalize 0 " + data.length + " auth=false",
                "query null 0 auth=false",
                "upload, finalize " + expectHeld + " " + (data.length - expectHeld) + " auth=false"
            ),
            log
        );
        // Progress went past what the session kept, then back to it after the cut.
        List<Long> seen = new ArrayList<>(p.seen);
        int back = seen.lastIndexOf(expectHeld);
        assertTrue(seen.toString(), back > 0);
        long before = 0;
        for (int i = 0; i < back; i++) before = Math.max(before, seen.get(i));
        assertTrue("progress reached " + before + " before the cut", before > expectHeld);
    }

    @Test
    public void aCutWhoseBytesTheSessionKeptAllOfResumesFromThere() throws Exception {
        // The client may have written past what reached the server: the session's offset still rules.
        aCutResumesFromWhatTheSessionKept(Long.MAX_VALUE, MIB + 4321);
    }

    @Test
    public void aCutWhoseBytesTheSessionKeptSomeOfResumesFromThere() throws Exception {
        aCutResumesFromWhatTheSessionKept(333_333, 333_333);
    }

    @Test
    public void aCutWhoseBytesTheSessionKeptNoneOfResumesFromTheStart() throws Exception {
        aCutResumesFromWhatTheSessionKept(0, 0);
    }

    @Test
    public void anUploadStartedAgainAfterItsRunEndedMidRequestCarriesOn() throws Exception {
        // As after the process is killed mid-request: the first run ends at the cut, a fresh one carries on.
        byte[] data = Bytes.pattern(2 * MIB);
        File f = Bytes.write(tmp.getRoot(), "v.mp4", data);
        server.cutCount.set(1);
        server.cutAfter = 700_001;
        server.keepOfCut = 500_000;
        expect(TransferException.Reason.NETWORK, () -> new Uploader(0, 1).run(server.url(), f, null, new Bytes.Recorder()));
        assertFalse(server.finalized);
        Reports p = new Reports();
        new Uploader(0, 1).run(server.url(), f, null, p);
        assertArrayEquals(data, server.bytes());
        assertEquals(Long.valueOf(500_000), p.seen.get(0));
        assertEquals("upload, finalize 500000 " + (data.length - 500_000) + " auth=false", server.log.get(server.log.size() - 1));
    }

    @Test
    public void aCutUsesOneRetryAndThreeAreAllowed() throws Exception {
        byte[] data = Bytes.pattern(MIB);
        File f = Bytes.write(tmp.getRoot(), "v.mp4", data);
        server.cutCount.set(3);
        server.cutAfter = 100_000;
        uploader().run(server.url(), f, null, new Bytes.Recorder());
        assertArrayEquals(data, server.bytes());
        assertEquals("three cut requests, then one that lands, each after a query", 8, server.log.size());
    }

    @Test
    public void aFourthCutGivesUpAsNetwork() throws Exception {
        File f = Bytes.write(tmp.getRoot(), "v.mp4", Bytes.pattern(MIB));
        server.cutCount.set(4);
        server.cutAfter = 100_000;
        server.keepOfCut = 0;
        expect(TransferException.Reason.NETWORK, () -> uploader().run(server.url(), f, null, new Bytes.Recorder()));
        assertFalse(server.finalized);
        assertEquals(8, server.log.size());
    }

    // ---- A stalled connection ----

    @Test
    public void aBodyThatStopsGoingEndsAsADroppedConnectionAndIsRetried() throws Exception {
        Http.stallMillis = 1000;
        byte[] data = Bytes.pattern(32 * MIB);
        File f = Bytes.write(tmp.getRoot(), "v.mp4", data);
        server.stallCount.set(1);
        server.stallAfter = MIB;
        long start = System.currentTimeMillis();
        expect(TransferException.Reason.NETWORK, () -> new Uploader(0, 1).run(server.url(), f, null, new Bytes.Recorder()));
        long took = System.currentTimeMillis() - start;
        assertTrue("ended after " + took + " ms", took >= 1000 && took < 10_000);
        // Starting again carries on, as after any dropped connection.
        new Uploader(0, 1).run(server.url(), f, null, new Bytes.Recorder());
        assertTrue(server.finalized);
        assertArrayEquals(data, server.bytes());
    }

    // ---- What the answer says ----

    @Test
    public void finishedOnlyWhenTheFinalizeLeavesTheSessionFinal() throws Exception {
        File f = Bytes.write(tmp.getRoot(), "v.mp4", Bytes.pattern(1000));
        server.answerActive = true;
        Bytes.Recorder p = new Bytes.Recorder();
        TransferException e = expect(TransferException.Reason.SIZE_MISMATCH, () -> uploader().run(server.url(), f, null, p));
        assertEquals(200, e.httpStatus);
        assertTrue("progress stayed below the total: " + p.bytes, p.bytes < 1000);
    }

    @Test
    public void aLostAnswerIsRetriedAndFindsTheSessionClosed() throws Exception {
        File f = Bytes.write(tmp.getRoot(), "v.mp4", Bytes.pattern(MIB));
        server.loseAnswerCount.set(1);
        TransferException e = expect(TransferException.Reason.SESSION_CLOSED, () ->
            uploader().run(server.url(), f, null, new Bytes.Recorder())
        );
        assertFalse(e.isResumable());
        assertEquals(3, server.log.size());
    }

    private TransferException refusedAt(long afterBytes, int status, String reason) throws Exception {
        File f = Bytes.write(tmp.getRoot(), "v.mp4", Bytes.pattern(2 * MIB));
        server.earlyCount.set(1);
        server.earlyAfter = afterBytes;
        server.earlyStatus = status;
        TransferException e = expect(reason, () -> uploader().run(server.url(), f, null, new Bytes.Recorder()));
        assertEquals(status, e.httpStatus);
        assertFalse(server.finalized);
        assertEquals("not retried", 2, server.log.size());
        return e;
    }

    @Test
    public void aRefusalBeforeTheBodyIsReportedWithItsReason() throws Exception {
        refusedAt(0, 403, TransferException.Reason.SESSION_REFUSED);
    }

    @Test
    public void aServerErrorBeforeTheBodyIsReportedWithItsReason() throws Exception {
        refusedAt(0, 503, TransferException.Reason.SERVER_ERROR);
    }

    @Test
    public void aRefusalPartWayThroughTheBodyIsReportedWithItsReason() throws Exception {
        refusedAt(MIB / 2, 403, TransferException.Reason.SESSION_REFUSED);
    }

    @Test
    public void aServerErrorPartWayThroughTheBodyIsReportedWithItsReason() throws Exception {
        refusedAt(MIB / 2, 503, TransferException.Reason.SERVER_ERROR);
    }

    @Test
    public void anExpiredSessionPartWayThroughTheBodyIsReportedWithItsReason() throws Exception {
        refusedAt(MIB / 2, 404, TransferException.Reason.SESSION_EXPIRED);
    }

    @Test
    public void aSessionAlreadyClosedIsNotTakenAsAccepted() throws Exception {
        // A server may close a session even when it refuses the finalize (the Firebase Storage emulator does): only the object's metadata can say.
        byte[] data = Bytes.pattern(1000);
        File f = Bytes.write(tmp.getRoot(), "v.mp4", data);
        server.hold(data);
        server.finalizeNow();
        TransferException e = expect(TransferException.Reason.SESSION_CLOSED, () ->
            uploader().run(server.url(), f, null, new Bytes.Recorder())
        );
        assertFalse(e.isResumable());
        assertEquals("only the query was sent", 1, server.log.size());
    }

    @Test
    public void aMissingFileFails() {
        expect(TransferException.Reason.FILE_MISSING, () ->
            uploader().run(server.url(), new File(tmp.getRoot(), "gone.mp4"), null, new Bytes.Recorder())
        );
    }

    @Test
    public void anExpiredSessionFails() throws Exception {
        File f = Bytes.write(tmp.getRoot(), "v.mp4", Bytes.pattern(10));
        server.failStatus = 404;
        server.failCount.set(1);
        TransferException e = expect(TransferException.Reason.SESSION_EXPIRED, () ->
            uploader().run(server.url(), f, null, new Bytes.Recorder())
        );
        assertEquals(404, e.httpStatus);
    }

    @Test
    public void aServerThatHoldsMoreThanTheFileFails() throws Exception {
        File f = Bytes.write(tmp.getRoot(), "v.mp4", Bytes.pattern(10));
        server.hold(Bytes.pattern(20));
        expect(TransferException.Reason.SIZE_MISMATCH, () -> uploader().run(server.url(), f, null, new Bytes.Recorder()));
    }

    @Test
    public void aNetworkThatStaysDownGivesUpAsNetwork() throws Exception {
        File f = Bytes.write(tmp.getRoot(), "v.mp4", Bytes.pattern(10));
        String url = server.url();
        server.close();
        expect(TransferException.Reason.NETWORK, () -> uploader().run(url, f, null, new Bytes.Recorder()));
    }

    @Test
    public void aRedirectIsNotFollowed() throws Exception {
        File f = Bytes.write(tmp.getRoot(), "v.mp4", Bytes.pattern(MIB));
        server.failStatus = 307;
        server.failCount.set(1);
        TransferException e = expect(TransferException.Reason.SESSION_REFUSED, () ->
            uploader().run(server.url(), f, Collections.singletonMap("Authorization", "Bearer t"), new Bytes.Recorder())
        );
        assertEquals(307, e.httpStatus);
        assertTrue(e.getMessage(), e.getMessage().contains("redirect"));
        assertEquals("one request, nothing after the redirect", 1, server.log.size());
    }

    // ---- Progress and stops ----

    @Test
    public void progressIsTheOffsetPlusTheBytesSentAndStaysBelowTheTotalUntilConfirmed() throws Exception {
        byte[] data = Bytes.pattern(3 * MIB);
        File f = Bytes.write(tmp.getRoot(), "v.mp4", data);
        server.hold(Arrays.copyOf(data, MIB));
        Reports p = new Reports();
        uploader().run(server.url(), f, null, p);
        List<Long> seen = new ArrayList<>(p.seen);
        assertEquals(Long.valueOf(MIB), seen.get(0));
        assertTrue("reported per piece of the body: " + seen.size(), seen.size() > 10);
        for (int i = 1; i < seen.size(); i++) assertTrue(seen.toString(), seen.get(i) >= seen.get(i - 1));
        for (int i = 0; i < seen.size() - 1; i++) assertTrue(seen.toString(), seen.get(i) < data.length);
        assertEquals(Long.valueOf(data.length - 1), seen.get(seen.size() - 2));
        assertEquals(Long.valueOf(data.length), seen.get(seen.size() - 1));
    }

    @Test
    public void aStopDuringTheRequestEndsItAndSendsNothingMore() throws Exception {
        byte[] data = Bytes.pattern(8 * MIB);
        File f = Bytes.write(tmp.getRoot(), "v.mp4", data);
        Bytes.Recorder p = new Bytes.Recorder();
        p.stopAt = 2 * MIB;
        expect(TransferException.Reason.CANCELLED, () -> uploader().run(server.url(), f, null, p));
        assertFalse(server.finalized);
        assertEquals("the query and the one request, no retry", 2, server.log.size());
        assertTrue("the body ended part-way: " + server.read, server.read < data.length);
    }

    /**
     * Uploads 1 MiB read at 1 Mbit/s, stopped with {@code reason} the moment the last byte is
     * written: the body is in the send buffer by then, so the request waits for its answer.
     */
    private void aStopOnceTheBodyIsWritten(String reason) throws Exception {
        int size = MIB;
        File f = Bytes.write(tmp.getRoot(), "v.mp4", Bytes.pattern(size));
        server.bytesPerSecond = 128 * 1024;
        Bytes.Recorder p = new Bytes.Recorder();
        p.stopAt = size - 1;
        p.stopWith = reason;
        assertEquals(size, uploader().run(server.url(), f, null, p));
        assertEquals("the stop came after the last write", reason, p.stop);
        assertTrue(server.finalized);
        assertEquals("the query and the one request: " + server.log, 2, server.log.size());
    }

    @Test
    public void aCancelAfterTheLastWriteEndsAsTheAnswerSays() throws Exception {
        aStopOnceTheBodyIsWritten(TransferException.Reason.CANCELLED);
    }

    @Test
    public void aSystemStopAfterTheLastWriteEndsAsTheAnswerSays() throws Exception {
        aStopOnceTheBodyIsWritten(TransferException.Reason.STOPPED_BY_SYSTEM);
    }

    @Test
    public void aStopWhileTheLastPieceIsReportedEndsAsTheAnswerSays() throws Exception {
        int size = MIB;
        File f = Bytes.write(tmp.getRoot(), "v.mp4", Bytes.pattern(size));
        // The report of the last piece takes 300 ms (a slow save), with a stop asked at its start.
        Bytes.Recorder p = new Bytes.Recorder() {
            @Override
            public void onBytes(long bytes, long total) {
                super.onBytes(bytes, total);
                if (bytes == size - 1 && stop == null) {
                    stop = TransferException.Reason.CANCELLED;
                    try {
                        Thread.sleep(300);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        };
        assertEquals(size, uploader().run(server.url(), f, null, p));
        assertEquals(TransferException.Reason.CANCELLED, p.stop);
        assertTrue(server.finalized);
        assertEquals("the query and the one request: " + server.log, 2, server.log.size());
    }

    @Test
    public void aStopBeforeTheRequestSendsNoBody() throws Exception {
        for (String reason : Arrays.asList(TransferException.Reason.CANCELLED, TransferException.Reason.STOPPED_BY_SYSTEM)) {
            server.close();
            server = new ResumableServer(true);
            File f = Bytes.write(tmp.getRoot(), "v.mp4", Bytes.pattern(MIB));
            Bytes.Recorder p = new Bytes.Recorder();
            // Asked by the report the query's answer makes.
            p.stopAt = 0;
            p.stopWith = reason;
            expect(reason, () -> uploader().run(server.url(), f, null, p));
            assertEquals(reason, Collections.singletonList("query null 0 auth=false"), server.log);
            assertEquals(reason, 0, server.read);
        }
    }

    // ---- Memory ----

    @Test
    public void aFileSeveralTimesTheHeapStreamsThroughWhole() throws Exception {
        long heap = Runtime.getRuntime().maxMemory();
        long size = 3 * heap + 12345;
        Assume.assumeTrue("a heap of " + heap + " bytes is too large for a file three times its size", size < 2L * 1024 * MIB);
        System.out.println("heap " + heap + " bytes, file " + size + " bytes");
        server.close();
        server = new ResumableServer(false);
        File f = new File(tmp.getRoot(), "big.bin");
        MessageDigest want = MessageDigest.getInstance("SHA-256");
        byte[] piece = Bytes.pattern(MIB);
        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(f))) {
            for (long done = 0; done < size; ) {
                int n = (int) Math.min(piece.length, size - done);
                out.write(piece, 0, n);
                want.update(piece, 0, n);
                done += n;
            }
        }
        assertEquals(size, uploader().run(server.url(), f, null, new Bytes.Recorder()));
        assertEquals(size, server.held());
        assertArrayEquals(want.digest(), server.sha256());
    }

    interface Call {
        void run() throws Exception;
    }

    static TransferException expect(String reason, Call call) {
        try {
            call.run();
        } catch (TransferException e) {
            assertEquals(e.getMessage(), reason, e.reason);
            return e;
        } catch (Exception e) {
            throw new AssertionError("expected a TransferException, got " + e, e);
        }
        fail("expected " + reason);
        return null;
    }
}
