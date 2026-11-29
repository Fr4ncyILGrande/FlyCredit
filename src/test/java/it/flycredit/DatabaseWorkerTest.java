package it.flycredit;

import it.flycredit.core.CreditException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class DatabaseWorkerTest {
    @Test void aSecondOpenCannotRedirectAcceptedAccountWritesOrLeakTheFirstFile() throws Exception {
        var worker = new DatabaseWorker();
        var id = UUID.randomUUID();
        Path first = temp.resolve("first.db"), second = temp.resolve("second.db");
        worker.open(first);
        try {
            worker.submit(s -> s.addCredit(id, 2_000, "console")).join();
            assertThrows(ExecutionException.class, () -> worker.open(second));
            assertEquals(2_000L, worker.submit(s -> s.account(id).available()).join());
            assertFalse(java.nio.file.Files.exists(second));
        } finally { worker.close(); }
        try (var again = new it.flycredit.core.CreditStore(first)) { assertEquals(2_000, again.account(id).available()); }
    }
    @TempDir Path temp;
    @Test void concurrentAwardsTransfersAndSettlementsConserveEveryAccount() throws Exception {
        int count = 64;
        var worker = new DatabaseWorker();
        worker.open(temp.resolve("players.db"));
        var clients = Executors.newFixedThreadPool(8);
        var ready = new CountDownLatch(1);
        var submitted = new java.util.ArrayList<Future<?>>();
        try {
            for (int i = 0; i < count; i++) {
                UUID id = new UUID(0, i + 1);
                worker.submit(s -> s.addCredit(id, 10_000, "console")).join();
            }
            for (int i = 0; i < count; i++) {
                UUID from = new UUID(0, i + 1), to = new UUID(0, (i+1)%count + 1), token = UUID.randomUUID();
                submitted.add(clients.submit(() -> {
                    ready.await();
                    worker.submit(s -> s.reserve(from, token, 4_000)).join();
                    worker.submit(s -> { s.transfer(from, to, 1_500); return null; }).join();
                    worker.critical(s -> { s.checkpoint(from, token, 3_000, true); return null; }).join();
                    return null;
                }));
            }
            ready.countDown();
            for (var result : submitted) result.get(15, TimeUnit.SECONDS);
            for (int i = 0; i < count; i++) {
                UUID id = new UUID(0, i + 1);
                var account = worker.submit(s -> s.account(id)).join();
                assertEquals(9_000, account.available()); assertEquals(0, account.reserved());
                assertEquals(1_000, account.used()); assertEquals(1_500, account.sent()); assertEquals(1_500, account.received());
            }
        } finally { ready.countDown(); clients.shutdownNow(); worker.close(); }
    }
    @Test void anAcceptedSettlementDrainsEvenWhenTheOrdinaryQueueIsFull() throws Exception {
        var worker = new DatabaseWorker(1, 1);
        worker.open(temp.resolve("burst.db"));
        UUID id = UUID.randomUUID(), session = UUID.randomUUID();
        worker.submit(s -> { s.addCredit(id, 1000, "console"); return s.reserve(id, session, 900); }).join();
        var blocked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try {
            var read = worker.submit(s -> { blocked.countDown(); release.await(); return null; });
            assertTrue(blocked.await(3, TimeUnit.SECONDS));
            var checkpoint = worker.critical(s -> { s.checkpoint(id, session, 800, false); return null; });
            var settlement = worker.critical(s -> { s.checkpoint(id, session, 750, true); return null; });
            release.countDown();
            CompletableFuture.allOf(read, checkpoint, settlement).get(3, TimeUnit.SECONDS);
            var account = worker.submit(s -> s.account(id)).join();
            assertEquals(850, account.available());
            assertEquals(150, account.used());
        } finally { release.countDown(); worker.close(); }
    }

    @Test void workerErrorCompletesTheFutureAndReleasesTheCommandSlot() throws Exception {
        var worker = new DatabaseWorker(1, 8);
        worker.open(temp.resolve("worker-error.db"));
        try {
            var failed = worker.submit(s -> { throw new AssertionError("test operation"); });
            var error = assertThrows(ExecutionException.class, () -> failed.get(2, TimeUnit.SECONDS));
            assertInstanceOf(AssertionError.class, error.getCause());
            assertEquals(3, worker.submit(s -> 3).join());
        } finally { worker.close(); }
    }
    @Test void cancellingThePublicFutureKeepsItsSlotUntilTheOperationFinishes() throws Exception {
        DatabaseWorker worker = new DatabaseWorker(1, 8);
        worker.open(temp.resolve("cancel.db"));
        CountDownLatch entered = new CountDownLatch(1), finish = new CountDownLatch(1);
        try {
            var submitted = worker.submit(s -> { entered.countDown(); finish.await(); return null; });
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            assertTrue(submitted.cancel(false));
            assertThrows(CompletionException.class, () -> worker.submit(s -> 1).join());
            finish.countDown();
            worker.critical(s -> null).get(3, TimeUnit.SECONDS);
            assertEquals(1, worker.submit(s -> 1).get(3, TimeUnit.SECONDS));
        } finally { finish.countDown(); worker.close(); }
    }
    @Test void overloadRejectsCommandsButStillSettlesReservedCredit() throws Exception {
        DatabaseWorker worker = new DatabaseWorker(1, 8);
        worker.open(temp.resolve("test.db"));
        UUID id = UUID.randomUUID(), session = UUID.randomUUID();
        worker.submit(s -> { s.addCredit(id, 1000, "test"); s.reserve(id, session, 1000); return null; }).get(3, TimeUnit.SECONDS);
        CountDownLatch entered = new CountDownLatch(1), unblock = new CountDownLatch(1);
        try {
            var first = worker.submit(s -> { entered.countDown(); if (!unblock.await(3, TimeUnit.SECONDS)) throw new AssertionError("timeout"); return null; });
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            var rejected = worker.submit(s -> s.account(id));
            assertInstanceOf(CreditException.class, assertThrows(CompletionException.class, rejected::join).getCause());
            var settlement = worker.critical(s -> { s.checkpoint(id, session, 900, true); return null; });
            unblock.countDown(); first.get(3, TimeUnit.SECONDS); settlement.get(3, TimeUnit.SECONDS);
            assertEquals(900, worker.submit(s -> s.account(id)).get(3, TimeUnit.SECONDS).available());
        } finally { unblock.countDown(); worker.close(); }
    }
    @Test void shutdownDrainsAcceptedWritesAndRejectsNewOnes() throws Exception {
        DatabaseWorker worker = new DatabaseWorker();
        Path file = temp.resolve("test.db"); worker.open(file);
        UUID id = UUID.randomUUID();
        for (int i = 0; i < 50; i++) worker.critical(s -> s.addCredit(id, 1, "test"));
        worker.close();
        try (var store = new it.flycredit.core.CreditStore(file)) { assertEquals(50, store.account(id).available()); }
        assertThrows(CompletionException.class, () -> worker.submit(s -> s.account(id)).join());
    }

    @Test void aFailedRecoveryRunsNoQueuedCommandAndReleasesTheDatabase() throws Exception {
        Path file = temp.resolve("recover.db");
        var id = UUID.randomUUID();
        var token = UUID.randomUUID();
        try (var old = new it.flycredit.core.CreditStore(file)) {
            old.addCredit(id, 10_000, "console");
            old.reserve(id, token, 5_000);
        }
        try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite:" + file); var st = db.createStatement()) {
            st.execute("CREATE TRIGGER hold_reservation BEFORE UPDATE OF reserved ON accounts BEGIN SELECT RAISE(IGNORE); END");
        }
        var worker = new DatabaseWorker();
        var ran = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            var opening = worker.openAndRecover(file);
            var next = worker.submit(s -> { ran.set(true); return s.addCredit(id, 1_000, "console"); });
            assertInstanceOf(java.sql.SQLException.class, assertThrows(CompletionException.class, opening::join).getCause());
            assertThrows(CompletionException.class, next::join);
            assertFalse(ran.get());
            try (var other = new it.flycredit.core.CreditStore(file)) {
                assertEquals(5_000, other.account(id).available());
                assertEquals(5_000, other.account(id).reserved());
            }
            try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite:" + file); var st = db.createStatement()) {
                st.execute("DROP TRIGGER hold_reservation");
            }
            assertEquals(1, worker.openAndRecover(file).join());
            assertEquals(10_000, worker.submit(s -> s.account(id).available()).join());
        } finally { worker.close(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void aWriterCallbackCannotWaitForItsOwnQueueOrDiscardAcceptedCredit(boolean close) throws Exception {
        Path file = temp.resolve("callback.db");
        var worker = new DatabaseWorker();
        worker.open(file);
        UUID owner = UUID.randomUUID();
        var started = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        var thread = new java.util.concurrent.atomic.AtomicReference<Thread>();
        try {
            var first = worker.submit(store -> {
                thread.set(Thread.currentThread());
                started.countDown(); proceed.await();
                return store.addCredit(owner, 10, "test");
            });
            assertTrue(started.await(3, TimeUnit.SECONDS));
            var callback = first.thenApply(row -> {
                assertSame(thread.get(), Thread.currentThread());
                return assertThrows(IllegalStateException.class, () -> {
                    if (close) worker.close();
                    else worker.open(file);
                });
            });
            var accepted = worker.critical(store -> store.addCredit(owner, 20, "test"));
            proceed.countDown();
            try { callback.get(3, TimeUnit.SECONDS); }
            finally { if (!callback.isDone()) thread.get().interrupt(); }
            assertEquals(30, accepted.get(3, TimeUnit.SECONDS).available());
            assertEquals(30, worker.submit(store -> store.account(owner).available()).get(3, TimeUnit.SECONDS));
        } finally {
            proceed.countDown();
            worker.close();
        }
        try (var reopened = new it.flycredit.core.CreditStore(file)) {
            assertEquals(30, reopened.account(owner).available());
        }
    }
}
