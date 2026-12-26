package io.github.sandman92.backgroundtransfer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** {@code wifiOnly} transfers: kept with the record, run only on an allowed connection, never on another. */
public class WifiOnlyTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private FakeStorage server;
    private TransferStore store;
    private final List<String> events = new ArrayList<>();

    @Before
    public void up() throws Exception {
        server = new FakeStorage();
        server.object = Bytes.pattern(200_000);
        Runner.retries = 2;
        Runner.backoffMillis = 1;
        store = new TransferStore(new File(tmp.getRoot(), "store/transfers.json"));
        Runner.setEvents((name, r) -> {
            synchronized (events) {
                events.add(name + " " + r.id + " " + r.state);
            }
        });
    }

    @After
    public void down() {
        Runner.setEvents(null);
        Runner.end(TransferRecord.UPLOAD);
        Runner.end(TransferRecord.DOWNLOAD);
        server.close();
    }

    private TransferRecord download(String id, boolean wifiOnly) {
        TransferRecord r = new TransferRecord();
        r.id = id;
        r.direction = TransferRecord.DOWNLOAD;
        r.url = server.url("/object");
        r.path = new File(tmp.getRoot(), id + ".mp4").getPath();
        r.wifiOnly = wifiOnly;
        return r;
    }

    private Runner.Outcome drain(String direction, RunnerTest.Host host) {
        assertTrue(Runner.begin(direction));
        return Runner.drain(store, direction, host);
    }

    private TransferRecord get(String id) {
        return store.get(TransferRecord.DOWNLOAD, id);
    }

    private List<String> states() {
        List<String> out = new ArrayList<>();
        synchronized (events) {
            for (String e : events) if (e.startsWith("stateChange")) out.add(e);
        }
        return out;
    }

    // The option and the record.

    @Test
    public void theRecordCarriesWifiOnlyOnlyWhenSet() throws Exception {
        TransferRecord on = Runner.enqueue(store, download("on", true)).record;
        TransferRecord off = Runner.enqueue(store, download("off", false)).record;
        assertTrue(on.toJson(true).getBoolean("wifiOnly"));
        assertFalse(off.toJson(true).has("wifiOnly"));
        assertFalse(off.toJson(false).has("wifiOnly"));
    }

    @Test
    public void wifiOnlyIsStoredAndOutlivesTheProcess() {
        Runner.enqueue(store, download("a", true));
        TransferStore reloaded = new TransferStore(new File(tmp.getRoot(), "store/transfers.json"));
        assertTrue(reloaded.get(TransferRecord.DOWNLOAD, "a").wifiOnly);
    }

    @Test
    public void aRecordFromAnEarlierVersionIsNotWifiOnly() throws Exception {
        JSONObject old = new JSONObject();
        old.put("id", "a");
        old.put("direction", "download");
        old.put("state", "queued");
        old.put("url", "https://x/y");
        old.put("path", "/data/a");
        assertFalse(TransferRecord.fromJson(old).wifiOnly);
    }

    @Test
    public void theOptionIsCheckedWithTheWrappersWords() {
        assertNull(TransferPaths.checkWifiOnly(null));
        assertNull(TransferPaths.checkWifiOnly(true));
        assertNull(TransferPaths.checkWifiOnly(false));
        for (Object bad : Arrays.asList("yes", 1, 0, JSONObject.NULL, new JSONObject())) {
            assertEquals(String.valueOf(bad), "wifiOnly must be true or false", TransferPaths.checkWifiOnly(bad));
        }
    }

    @Test
    public void startingAQueuedTransferAgainKeepsItsWifiOnly() {
        Runner.enqueue(store, download("a", true));
        Runner.Enqueued again = Runner.enqueue(store, download("a", false));
        assertFalse(again.started);
        assertTrue(get("a").wifiOnly);
    }

    @Test
    public void startingAnEndedTransferAgainTakesTheWifiOnlyGivenThen() {
        Runner.enqueue(store, download("a", true));
        Runner.cancel(store, TransferRecord.DOWNLOAD, "a");
        Runner.enqueue(store, download("a", false));
        assertFalse(get("a").wifiOnly);
        Runner.cancel(store, TransferRecord.DOWNLOAD, "a");
        Runner.enqueue(store, download("a", true));
        assertTrue(get("a").wifiOnly);
    }

    // Android 14+: the job.

    @Test
    public void theJobLeavesAWifiOnlyTransferQueuedWithNoAllowedConnection() {
        RunnerTest.Host job = new RunnerTest.Host(true);
        job.connections.allowed = false;
        Runner.enqueue(store, download("w", true));
        assertEquals(Runner.Outcome.WAITING, drain(TransferRecord.DOWNLOAD, job));
        TransferRecord w = get("w");
        assertEquals(TransferRecord.QUEUED, w.state);
        assertNull(w.reason);
        assertEquals(0, w.idleRuns);
        assertTrue("the server got nothing", server.log.isEmpty());
        assertEquals(Arrays.asList("stateChange w queued"), states());
        assertNull("nothing to post a notification for", Runner.shown(store, TransferRecord.DOWNLOAD, job.connections));
    }

    @Test
    public void aTransferWithoutTheOptionGoesPastAWaitingOne() {
        RunnerTest.Host job = new RunnerTest.Host(true);
        job.connections.allowed = false;
        Runner.enqueue(store, download("w", true));
        Runner.enqueue(store, download("n", false));
        assertEquals("n", Runner.shown(store, TransferRecord.DOWNLOAD, job.connections).id);
        assertEquals(Runner.Outcome.WAITING, drain(TransferRecord.DOWNLOAD, job));
        assertEquals(TransferRecord.FINISHED, get("n").state);
        assertEquals(TransferRecord.QUEUED, get("w").state);
        assertEquals("one request, n's", 1, server.log.size());
        assertEquals("n's requests open on the default network", 0, job.connections.opened.get() + job.connections.refused.get());
    }

    @Test
    public void onAnAllowedConnectionTheOrderIsAsBefore() {
        RunnerTest.Host job = new RunnerTest.Host(true);
        Runner.enqueue(store, download("w", true));
        Runner.enqueue(store, download("n", false));
        assertEquals(Runner.Outcome.DONE, drain(TransferRecord.DOWNLOAD, job));
        assertEquals(
            Arrays.asList(
                "stateChange w queued",
                "stateChange n queued",
                "stateChange w running",
                "stateChange w finished",
                "stateChange n running",
                "stateChange n finished"
            ),
            states()
        );
        assertEquals("w's request went on the allowed connection", 1, job.connections.opened.get());
    }

    @Test
    public void theWaitingTransferRunsOnceAnAllowedConnectionAppears() {
        RunnerTest.Host job = new RunnerTest.Host(true);
        job.connections.allowed = false;
        Runner.enqueue(store, download("w", true));
        assertEquals(Runner.Outcome.WAITING, drain(TransferRecord.DOWNLOAD, job));
        RunnerTest.Host unmetered = new RunnerTest.Host(true);
        assertEquals(Runner.Outcome.DONE, drain(TransferRecord.DOWNLOAD, unmetered));
        assertEquals(TransferRecord.FINISHED, get("w").state);
    }

    @Test
    public void whenTheAllowedConnectionGoesPartWayTheJobSendsNothingMoreAndCarriesOnLater() {
        RunnerTest.Host job = new RunnerTest.Host(true);
        Runner.enqueue(store, download("w", true));
        Runner.enqueue(store, download("n", false));
        server.dropCount.set(1);
        dropAllowedOnFirstBytes(job, "w");
        assertEquals(Runner.Outcome.WAITING, drain(TransferRecord.DOWNLOAD, job));
        TransferRecord w = get("w");
        assertEquals(TransferRecord.QUEUED, w.state);
        assertTrue("its part is kept: " + w.bytes, w.bytes > 0 && w.bytes < server.object.length);
        assertEquals("the retry refused before sending, and not tried again", 1, job.connections.refused.get());
        assertEquals("n went past it", TransferRecord.FINISHED, get("n").state);
        assertEquals("w's first request and n's only", 2, server.log.size());

        RunnerTest.Host unmetered = new RunnerTest.Host(true);
        assertEquals(Runner.Outcome.DONE, drain(TransferRecord.DOWNLOAD, unmetered));
        assertEquals(TransferRecord.FINISHED, get("w").state);
        assertTrue("carried on from its part", server.log.get(2).contains("range=bytes=" + w.bytes + "-"));
    }

    @Test
    public void aSystemStopOfAWifiOnlyTransferIsRescheduledAsBefore() {
        RunnerTest.Host job = new RunnerTest.Host(true);
        job.stop = TransferException.Reason.STOPPED_BY_SYSTEM;
        job.connections.allowed = false;
        TransferRecord w = Runner.enqueue(store, download("w", true)).record;
        w.state = TransferRecord.RUNNING;
        store.put(w);
        assertEquals(Runner.Outcome.RESCHEDULE, drain(TransferRecord.DOWNLOAD, job));
        assertEquals(TransferRecord.QUEUED, get("w").state);
    }

    @Test
    public void aWifiOnlyUploadSendsNothingWithoutAnAllowedConnection() throws Exception {
        RunnerTest.Host job = new RunnerTest.Host(true);
        job.connections.allowed = false;
        TransferRecord u = upload("u", true);
        Runner.enqueue(store, u);
        assertEquals(Runner.Outcome.WAITING, drain(TransferRecord.UPLOAD, job));
        assertTrue(server.log.isEmpty());
        job.connections.allowed = true;
        assertEquals(Runner.Outcome.DONE, drain(TransferRecord.UPLOAD, job));
        assertEquals(TransferRecord.FINISHED, store.get(TransferRecord.UPLOAD, "u").state);
        assertEquals("the query and the upload, both on the allowed connection", 2, job.connections.opened.get());
    }

    // Android 6 to 13: the worker.

    @Test
    public void theWorkerReportsAWifiOnlyTransferInterruptedAtTheStart() {
        FakeConnections connections = new FakeConnections();
        connections.allowed = false;
        TransferRecord w = Runner.enqueue(store, download("w", true), connections, false);
        assertEquals(TransferRecord.INTERRUPTED, w.state);
        assertEquals(TransferException.Reason.NETWORK, w.reason);
        assertEquals(TransferRecord.INTERRUPTED, get("w").state);
        assertEquals(Arrays.asList("stateChange w queued", "stateChange w interrupted"), states());
        assertTrue(server.log.isEmpty());
    }

    @Test
    public void theJobPlatformKeepsItQueuedAtTheStart() {
        FakeConnections connections = new FakeConnections();
        connections.allowed = false;
        assertEquals(TransferRecord.QUEUED, Runner.enqueue(store, download("w", true), connections, true).state);
    }

    @Test
    public void theWorkerReportsAQueuedWifiOnlyTransferAndRunsTheNext() {
        RunnerTest.Host worker = new RunnerTest.Host(false);
        Runner.enqueue(store, download("w", true));
        Runner.enqueue(store, download("n", false));
        worker.connections.allowed = false;
        assertEquals(Runner.Outcome.DONE, drain(TransferRecord.DOWNLOAD, worker));
        assertEquals(TransferRecord.INTERRUPTED, get("w").state);
        assertEquals(TransferException.Reason.NETWORK, get("w").reason);
        assertEquals(TransferRecord.FINISHED, get("n").state);
        assertEquals(1, server.log.size());
    }

    @Test
    public void whenTheAllowedConnectionGoesPartWayTheWorkerReportsItAndCarriesOn() {
        RunnerTest.Host worker = new RunnerTest.Host(false);
        Runner.enqueue(store, download("w", true));
        Runner.enqueue(store, download("n", false));
        server.dropCount.set(1);
        dropAllowedOnFirstBytes(worker, "w");
        assertEquals(Runner.Outcome.DONE, drain(TransferRecord.DOWNLOAD, worker));
        TransferRecord w = get("w");
        assertEquals(TransferRecord.INTERRUPTED, w.state);
        assertEquals(TransferException.Reason.NETWORK, w.reason);
        assertEquals(1, worker.connections.refused.get());
        assertEquals(TransferRecord.FINISHED, get("n").state);
        // Started again on an allowed connection, it carries on from where it stopped.
        worker.connections.allowed = true;
        long had = w.bytes;
        Runner.enqueue(store, download("w", true), worker.connections, false);
        drain(TransferRecord.DOWNLOAD, worker);
        assertEquals(TransferRecord.FINISHED, get("w").state);
        assertTrue(server.log.get(server.log.size() - 1).contains("range=bytes=" + had + "-"));
    }

    @Test
    public void withNoConnectionAtAllTheWorkerStopsAsBefore() {
        RunnerTest.Host worker = new RunnerTest.Host(false);
        Runner.enqueue(store, download("w", true));
        Runner.enqueue(store, download("n", false));
        server.dropCount.set(1);
        dropAllowedOnFirstBytes(worker, "w");
        worker.connections.connected = false;
        assertEquals(Runner.Outcome.INTERRUPTED, drain(TransferRecord.DOWNLOAD, worker));
        assertEquals(TransferRecord.QUEUED, get("n").state);
    }

    // A refused request, the queue's hand-off, the notification and a cancel.

    @Test
    public void aRefusedRequestIsNotRetriedAfterAPause() {
        Runner.retries = 3;
        Runner.backoffMillis = 400;
        RunnerTest.Host job = new RunnerTest.Host(true);
        Runner.enqueue(store, download("w", true));
        server.dropCount.set(1);
        dropAllowedOnFirstBytes(job, "w");
        long start = System.currentTimeMillis();
        assertEquals(Runner.Outcome.WAITING, drain(TransferRecord.DOWNLOAD, job));
        long took = System.currentTimeMillis() - start;
        assertEquals(1, job.connections.refused.get());
        assertTrue("one pause after the drop, none after the refusal: " + took + " ms", took < 1200);
    }

    @Test
    public void anUploadRefusedForWantOfAnAllowedConnectionIsNotRetried() {
        int[] tries = { 0 };
        TransferException e = null;
        try {
            UploadAdapters.withRetries(3, 400, new Bytes.Recorder(), () -> {
                tries[0]++;
                throw new TransferException(TransferException.Reason.NETWORK, "query", 0, new Connections.NoAllowedConnection());
            });
        } catch (TransferException thrown) {
            e = thrown;
        }
        assertEquals(TransferException.Reason.NETWORK, e.reason);
        assertTrue(e.isResumable());
        assertEquals(1, tries[0]);
    }

    @Test
    public void theMessageHoldsWithNoConnectionAtAll() {
        String message = new Connections.NoAllowedConnection().getMessage();
        assertEquals("no unmetered connection (wifiOnly)", message);
    }

    @Test
    public void aHostThatClaimsTheQueueAsADrainEndsKeepsIt() throws Exception {
        // The other job polls begin() to take the queue the moment a drain lets go; the drain's own
        // clean-up must not wipe that claim. The gap is narrow, so the hand-off runs many times.
        RunnerTest.Host job = new RunnerTest.Host(true);
        for (int i = 0; i < 3000; i++) {
            assertTrue(Runner.begin(TransferRecord.DOWNLOAD, "a"));
            boolean[] claimed = { false };
            boolean[] trying = { false };
            Thread other = new Thread(() -> {
                while (!Runner.begin(TransferRecord.DOWNLOAD, "b")) trying[0] = true;
                claimed[0] = true;
            });
            other.start();
            while (!trying[0]) Thread.onSpinWait();
            assertEquals(Runner.Outcome.DONE, Runner.drain(store, TransferRecord.DOWNLOAD, job));
            other.join(5000);
            assertTrue(claimed[0]);
            assertEquals("run " + i, "b", Runner.holder(TransferRecord.DOWNLOAD));
            Runner.end(TransferRecord.DOWNLOAD);
        }
    }

    @Test
    public void aCancelWhileTheWorkerLooksForANextTransferStaysCancelled() throws Exception {
        Runner.enqueue(store, download("w", true));
        // allowed() is asked between reading the queue and storing the transfer interrupted:
        // a cancel from another thread then must wait for the store, not be written over.
        FakeConnections connections = new FakeConnections() {
            @Override
            public boolean allowed() {
                Thread cancel = new Thread(() -> Runner.cancel(store, TransferRecord.DOWNLOAD, "w"));
                cancel.start();
                try {
                    cancel.join(300);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return false;
            }
        };
        assertNull(Runner.next(store, TransferRecord.DOWNLOAD, connections, false));
        for (int i = 0; i < 100 && !TransferRecord.CANCELLED.equals(get("w").state); i++) Thread.sleep(20);
        assertEquals(TransferRecord.CANCELLED, get("w").state);
    }

    @Test
    public void aJobStartingWhileTheOtherRunsATransferNamesThatOne() {
        RunnerTest.Host job = new RunnerTest.Host(true);
        Runner.enqueue(store, download("a", false));
        Runner.enqueue(store, download("b", false));
        String[] shown = { null };
        Runner.setEvents((name, r) -> {
            if (name.equals("stateChange") && r.id.equals("a") && TransferRecord.RUNNING.equals(r.state)) {
                shown[0] = Runner.shown(store, TransferRecord.DOWNLOAD, job.connections).id;
            }
        });
        drain(TransferRecord.DOWNLOAD, job);
        assertEquals("a", shown[0]);
    }

    // Off means unchanged.

    @Test
    public void aTransferWithoutTheOptionNeverAsksForAnAllowedConnection() {
        RunnerTest.Host job = new RunnerTest.Host(true);
        job.connections.allowed = false;
        Runner.enqueue(store, download("n", false));
        assertEquals(Runner.Outcome.DONE, drain(TransferRecord.DOWNLOAD, job));
        assertEquals(TransferRecord.FINISHED, get("n").state);
        assertEquals(0, job.connections.opened.get() + job.connections.refused.get());
    }

    private TransferRecord upload(String id, boolean wifiOnly) throws Exception {
        TransferRecord r = new TransferRecord();
        r.id = id;
        r.direction = TransferRecord.UPLOAD;
        r.url = server.url("/upload");
        r.path = Bytes.write(tmp.getRoot(), id + ".bin", Bytes.pattern(30_000)).getPath();
        r.wifiOnly = wifiOnly;
        return r;
    }

    /** Takes the allowed connection away once {@code id}'s request has its answer; the server then drops the connection. */
    private void dropAllowedOnFirstBytes(RunnerTest.Host host, String id) {
        Runner.setEvents((name, r) -> {
            synchronized (events) {
                events.add(name + " " + r.id + " " + r.state);
            }
            if (name.equals("progress") && r.id.equals(id)) host.connections.allowed = false;
        });
    }
}
