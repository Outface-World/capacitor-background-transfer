package io.github.sandman92.backgroundtransfer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * A {@code firebase-resumable} upload run by the {@link Runner} against a server read at a set
 * speed: a stop lands during the one request, and progress arrives a few times a second.
 */
public class UploadStopsTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final int KIB = 1024;
    private static final int MIB = 1024 * KIB;
    private ResumableServer server;
    private TransferStore store;
    /** Each event with the time it came: name, state, bytes. */
    private final List<Object[]> events = new ArrayList<>();

    @Before
    public void up() throws Exception {
        server = new ResumableServer(true);
        Runner.retries = 1;
        Runner.backoffMillis = 1;
        store = new TransferStore(new File(tmp.getRoot(), "store/transfers.json"));
        Runner.setEvents((name, r) -> {
            synchronized (events) {
                events.add(new Object[] { System.currentTimeMillis(), name, r.state, r.bytes, r.total });
            }
        });
    }

    @After
    public void down() {
        Runner.setEvents(null);
        Runner.end(TransferRecord.UPLOAD);
        Runner.retries = 3;
        Runner.backoffMillis = 2000;
        server.close();
    }

    private void enqueue(int size) throws Exception {
        TransferRecord r = new TransferRecord();
        r.id = "u";
        r.direction = TransferRecord.UPLOAD;
        r.url = server.url();
        r.path = Bytes.write(tmp.getRoot(), "u.bin", Bytes.pattern(size)).getPath();
        Runner.enqueue(store, r);
    }

    /** Runs the queue on another thread; the outcome lands in {@code outcome[0]}. */
    private Thread drain(RunnerTest.Host host, Runner.Outcome[] outcome) {
        assertTrue(Runner.begin(TransferRecord.UPLOAD));
        Thread t = new Thread(() -> outcome[0] = Runner.drain(store, TransferRecord.UPLOAD, host));
        t.start();
        return t;
    }

    private void waitForBytes(long n) throws InterruptedException {
        long until = System.currentTimeMillis() + 10_000;
        while (server.read < n) {
            if (System.currentTimeMillis() > until) throw new AssertionError("the server read only " + server.read);
            Thread.sleep(10);
        }
    }

    /** When the first {@code stateChange} to {@code state} came, or -1. */
    private long when(String state) {
        synchronized (events) {
            for (Object[] e : events) if (e[1].equals("stateChange") && e[2].equals(state)) return (long) e[0];
        }
        return -1;
    }

    @Test
    public void aCancelDuringTheRequestIsReportedWithinTwoSecondsAndNothingMoreIsSent() throws Exception {
        server.bytesPerSecond = 128 * KIB; // 1 Mbit/s
        enqueue(8 * MIB);
        Runner.Outcome[] outcome = new Runner.Outcome[1];
        Thread t = drain(new RunnerTest.Host(true), outcome);
        waitForBytes(256 * KIB);
        long asked = System.currentTimeMillis();
        Runner.cancel(store, TransferRecord.UPLOAD, "u");
        t.join(10_000);
        long reported = when(TransferRecord.CANCELLED);
        assertTrue("cancelled reported", reported > 0);
        assertTrue("reported " + (reported - asked) + " ms after the cancel", reported - asked < 2000);
        assertEquals(Runner.Outcome.DONE, outcome[0]);
        assertEquals(TransferException.Reason.CANCELLED, store.get(TransferRecord.UPLOAD, "u").reason);
        Thread.sleep(500);
        assertFalse(server.finalized);
        assertEquals("the query and the one request, nothing after: " + server.log, 2, server.log.size());
    }

    private void aSystemStopDuringTheRequest(boolean job, String state) throws Exception {
        server.bytesPerSecond = 128 * KIB;
        enqueue(8 * MIB);
        RunnerTest.Host host = new RunnerTest.Host(job);
        Runner.Outcome[] outcome = new Runner.Outcome[1];
        Thread t = drain(host, outcome);
        waitForBytes(256 * KIB);
        long asked = System.currentTimeMillis();
        host.stop = TransferException.Reason.STOPPED_BY_SYSTEM;
        t.join(10_000);
        long reported = -1;
        synchronized (events) {
            for (Object[] e : events) if ((long) e[0] >= asked && e[1].equals("stateChange") && e[2].equals(state)) reported = (long) e[0];
        }
        assertTrue(state + " reported", reported > 0);
        assertTrue("reported " + (reported - asked) + " ms after the stop", reported - asked < 2000);
        assertEquals(job ? Runner.Outcome.RESCHEDULE : Runner.Outcome.INTERRUPTED, outcome[0]);
        assertEquals(TransferException.Reason.STOPPED_BY_SYSTEM, store.get(TransferRecord.UPLOAD, "u").reason);
        assertFalse(server.finalized);
    }

    @Test
    public void theSystemStoppingTheJobDuringTheRequestPutsItBackInTheQueueWithinTwoSeconds() throws Exception {
        aSystemStopDuringTheRequest(true, TransferRecord.QUEUED);
    }

    @Test
    public void theSystemStoppingTheWorkerDuringTheRequestReportsItInterruptedWithinTwoSeconds() throws Exception {
        aSystemStopDuringTheRequest(false, TransferRecord.INTERRUPTED);
    }

    @Test
    public void progressComesAFewTimesASecondAndStaysBelowTheTotalUntilFinished() throws Exception {
        int size = 6 * MIB;
        server.bytesPerSecond = 2 * MIB;
        enqueue(size);
        long start = System.currentTimeMillis();
        Runner.Outcome[] outcome = new Runner.Outcome[1];
        drain(new RunnerTest.Host(true), outcome).join(30_000);
        long took = System.currentTimeMillis() - start;
        assertEquals(TransferRecord.FINISHED, store.get(TransferRecord.UPLOAD, "u").state);
        List<Long> bytes = new ArrayList<>();
        synchronized (events) {
            for (Object[] e : events) if (e[1].equals("progress")) bytes.add((long) e[3]);
        }
        assertTrue("small steps: " + bytes, bytes.size() >= 5);
        assertTrue(bytes.size() + " progress events in " + took + " ms", bytes.size() <= took / 250 + 3);
        for (int i = 0; i < bytes.size() - 1; i++) assertTrue(bytes.toString(), bytes.get(i) < size);
        assertEquals(Long.valueOf(size), bytes.get(bytes.size() - 1));
    }
}
