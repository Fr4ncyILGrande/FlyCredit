package it.flycredit.core;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class CreditStoreTest {
    @TempDir Path temp;
    CreditStore store;
    final UUID a = UUID.fromString("11111111-1111-4111-8111-111111111111");
    final UUID b = UUID.fromString("22222222-2222-4222-8222-222222222222");
    final UUID token = UUID.randomUUID();
    @Test void aWorkerErrorRollsBackTheWholeBatchAndTheConnectionCanContinue() throws Exception {
        store.addCredit(a, 1000, "console"); store.reserve(a, token, 1000);
        var interrupted = new AbstractList<CreditStore.Checkpoint>() {
            public int size() { return 2; }
            public CreditStore.Checkpoint get(int index) {
                if (index == 0) return new CreditStore.Checkpoint(a, token, 600, false);
                throw new LinkageError("simulated integration error");
            }
        };
        assertThrows(LinkageError.class, () -> store.checkpointAll(interrupted));
        assertEquals(1000, store.account(a).reserved());
        assertEquals(0, store.account(a).used());
        store.checkpoint(a, token, 700, true);
        assertEquals(700, store.account(a).available());
        assertEquals(300, store.account(a).used());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"3.44.5,DELETE","3.44.6,WAL","3.49.2,DELETE","3.50.3,DELETE",
            "3.50.7,WAL","3.51.2,DELETE","3.51.3,WAL","3.52.0,WAL","4.0.0,WAL"})
    void selectsJournalUsingTheNativeEnginesFixLevel(String version, String journal) {
        assertEquals(journal, CreditStore.journalFor(version));
    }

    @Test void aFailedSchemaUpgradeRollsBackMetadataAndLeavesOriginalRowsInPlace() throws Exception {
        Path old = temp.resolve("invalid-legacy.db");
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + old); var st = c.createStatement()) {
            st.execute("CREATE TABLE accounts(uuid TEXT PRIMARY KEY,name TEXT,available INTEGER,reserved INTEGER,used INTEGER,sent INTEGER,received INTEGER,ptm_ticks INTEGER,ptm_snapshot_at INTEGER)");
            st.execute("INSERT INTO accounts VALUES('legacy','Original',-1,2,3,4,5,6,7)");
            st.execute("PRAGMA user_version=1");
        }
        assertThrows(SQLException.class, () -> new CreditStore(old));
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + old); var st = c.createStatement()) {
            try (var row = st.executeQuery("SELECT name,available,received FROM accounts")) {
                assertTrue(row.next()); assertEquals("Original", row.getString(1));
                assertEquals(-1, row.getLong(2)); assertEquals(5, row.getLong(3));
            }
            try (var column = st.executeQuery("SELECT name FROM pragma_table_info('accounts') WHERE name='session_id'")) {
                assertFalse(column.next());
            }
            try (var version = st.executeQuery("PRAGMA user_version")) {
                assertTrue(version.next()); assertEquals(1, version.getInt(1));
            }
        }
    }
    @Test void anExistingSessionColumnWithAnOlderVersionIsPreserved() throws Exception {
        store.addCredit(a, 20_000, "console");
        store.reserve(a, token, 10_000);
        store.checkpoint(a, token, 7_000, false);
        store.close(); store = null;
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve("test.db")); var s = c.createStatement()) {
            s.execute("PRAGMA user_version=1");
        }
        store = new CreditStore(temp.resolve("test.db"));
        assertEquals(1, store.recoverSessions());
        assertEquals(0, store.recoverSessions());
        assertEquals(17_000, store.account(a).available());
        assertEquals(3_000, store.account(a).used());
    }

    @Test void futureSchemaIsRejectedWithoutChangingItsJournalMode() throws Exception {
        Path future = temp.resolve("future-format.db");
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + future); var s = c.createStatement()) {
            s.execute("PRAGMA user_version=99");
        }
        assertThrows(SQLException.class, () -> new CreditStore(future));
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + future); var s = c.createStatement();
             var r = s.executeQuery("PRAGMA journal_mode")) {
            assertTrue(r.next());
            assertEquals("delete", r.getString(1));
        }
    }

    @Test void fileAliasesCannotOpenAndRecoverAnActiveStoresReservations() throws Exception {
        Path alias = temp.resolve("other-name.db");
        try { java.nio.file.Files.createSymbolicLink(alias, temp.resolve("test.db")); }
        catch (UnsupportedOperationException | java.nio.file.FileSystemException unsupported) {
            Assumptions.abort("The test directory does not permit symbolic links.");
        }
        store.addCredit(a, 1000, "console"); store.reserve(a, token, 1000);
        assertThrows(Exception.class, () -> { try (var second = new CreditStore(alias)) { second.recoverSessions(); } });
        assertEquals(1000, store.account(a).reserved());
    }

    @Test void filledHistoryCountersRejectOnlyTheAffectedOperationBeforeMoneyMoves() throws Exception {
        store.addCredit(a, 1000, "console"); store.addCredit(b, 1000, "console");
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve("test.db")); var s = c.createStatement()) {
            s.execute("UPDATE accounts SET used=9223372036854775800, sent=9223372036854775800");
        }
        assertThrows(CreditException.class, () -> store.reserve(a, token, 10));
        assertThrows(CreditException.class, () -> store.transfer(a, b, 10));
        assertEquals(1000, store.account(a).available());
        assertEquals(1000, store.account(b).available());
        assertEquals(7, store.reserve(a, token, 7));
        store.checkpoint(a, token, 0, true);
        assertEquals(Long.MAX_VALUE, store.account(a).used());
    }
    @Test void invalidOptionalPlaytimeFieldsDoNotBlockMoneyOrOverwriteTheOriginalData() throws Exception {
        store.addCredit(a, 10_000, "console");
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve("test.db")); var st = c.createStatement()) {
            st.execute("UPDATE accounts SET ptm_ticks='unavailable', ptm_snapshot_at=-1");
            assertNull(store.account(a).playtimeTicks());
            assertNull(store.account(a).playtimeSnapshotAt());
            store.transfer(a, b, 1_000);
            try (var row = st.executeQuery("SELECT ptm_ticks,ptm_snapshot_at FROM accounts WHERE name IS NULL ORDER BY uuid LIMIT 1")) {
                assertTrue(row.next()); assertEquals("unavailable", row.getString(1)); assertEquals(-1, row.getLong(2));
            }
            assertEquals(9_000, store.account(a).available());
            assertEquals(1_000, store.account(b).received());
        }
    }

    @BeforeEach void open() throws Exception { store = new CreditStore(temp.resolve("test.db")); }
    @Test void twoFilesystemNamesForOneInodeCannotSplitTheJournal() throws Exception {
        Path alias = temp.resolve("linked.db");
        Assumptions.assumeTrue(alias.getFileSystem().supportedFileAttributeViews().contains("unix"));
        java.nio.file.Files.createLink(alias, temp.resolve("test.db"));
        store.addCredit(a, 1_000, "console");
        assertThrows(SQLException.class, () -> { try (var other = new CreditStore(alias)) {} });
        assertEquals(1_000, store.account(a).available());
    }

    @Test void aTemporaryWriterDoesNotAbortAnAcceptedTransfer() throws Exception {
        store.addCredit(a, 1_000, "console");
        try (var other = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve("test.db"));
             var sql = other.createStatement(); var thread = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            sql.execute("BEGIN IMMEDIATE");
            var entered = new java.util.concurrent.CountDownLatch(1);
            var transfer = thread.submit(() -> { entered.countDown(); store.transfer(a, b, 400); return null; });
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS));
            try {
                assertThrows(java.util.concurrent.TimeoutException.class,
                        () -> transfer.get(200, java.util.concurrent.TimeUnit.MILLISECONDS));
            } finally { sql.execute("COMMIT"); }
            transfer.get(3, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(600, store.account(a).available());
            assertEquals(400, store.account(b).available());
        }
    }

    @Test void aSkippedRecipientWriteRollsBackTheDebitAndTheAudit() throws Exception {
        store.addCredit(a, 1_000, "console"); store.observe(b, "Other", null);
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve("test.db")); var sql = c.createStatement()) {
            sql.execute("CREATE TRIGGER unavailable BEFORE UPDATE OF received ON accounts BEGIN SELECT RAISE(IGNORE); END");
            assertThrows(SQLException.class, () -> store.transfer(a, b, 400));
            assertEquals(1_000, store.account(a).available()); assertEquals(0, store.account(a).sent());
            assertEquals(0, store.account(b).available());
            try (var audit = sql.executeQuery("SELECT count(*) FROM audit WHERE kind='TRANSFER'")) {
                assertTrue(audit.next()); assertEquals(0, audit.getInt(1));
            }
        }
    }

    @Test void anAuditThatWasNotWrittenRollsBackTheAward() throws Exception {
        store.addCredit(a, 1_000, "console");
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve("test.db")); var sql = c.createStatement()) {
            sql.execute("CREATE TRIGGER unavailable BEFORE INSERT ON audit BEGIN SELECT RAISE(IGNORE); END");
            assertThrows(SQLException.class, () -> store.addCredit(a, 400, "console"));
            assertEquals(1_000, store.account(a).available());
        }
    }

    @Test void legacyAccountsWithoutAUniqueIdentifierAreRefusedWithTheirRowsIntact() throws Exception {
        Path file = temp.resolve("missing-key.db");
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + file); var sql = c.createStatement()) {
            sql.execute("CREATE TABLE accounts(uuid TEXT,name TEXT,available INTEGER,reserved INTEGER,used INTEGER,sent INTEGER,received INTEGER,ptm_ticks INTEGER,ptm_snapshot_at INTEGER)");
            sql.execute("INSERT INTO accounts VALUES ('duplicate','Legacy',500,0,0,0,0,NULL,NULL),('duplicate','Other',700,0,0,0,0,NULL,NULL)");
            sql.execute("PRAGMA user_version=1");
        }
        assertThrows(SQLException.class, () -> { try (var broken = new CreditStore(file)) {} });
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + file); var sql = c.createStatement();
             var row = sql.executeQuery("SELECT count(*),sum(available) FROM accounts")) {
            assertTrue(row.next()); assertEquals(2, row.getInt(1)); assertEquals(1_200, row.getLong(2));
        }
    }

    @Test void aSkippedRefundCannotBeAuditedAsSuccessful() throws Exception {
        store.addCredit(a, 1_000, "console"); store.reserve(a, token, 500);
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve("test.db")); var sql = c.createStatement()) {
            sql.execute("CREATE TRIGGER unavailable BEFORE UPDATE OF reserved ON accounts BEGIN SELECT RAISE(IGNORE); END");
            assertThrows(SQLException.class, () -> store.releaseReservation(a, token));
            assertThrows(SQLException.class, store::recoverSessions);
            try (var audit = sql.executeQuery("SELECT count(*) FROM audit WHERE kind='SESSION_END_REFUND'")) {
                assertTrue(audit.next()); assertEquals(0, audit.getInt(1));
            }
            sql.execute("DROP TRIGGER unavailable");
            assertEquals(1, store.recoverSessions()); assertEquals(1_000, store.account(a).available());
        }
    }

    @Test void canonicalizingAnUnambiguousLegacyUuidPreservesItsCreditAndStatistics() throws Exception {
        UUID legacy = UUID.fromString("abcdefab-1234-4444-9000-aaaa77bbbbcc");
        store.addCredit(legacy, 10_000, "console"); store.observe(legacy, "Legacy", 72_000L);
        store.reserve(legacy, token, 5_000); store.checkpoint(legacy, token, 4_000, false);
        store.close(); store = null;
        Path file = temp.resolve("test.db");
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + file); var sql = c.createStatement()) {
            sql.execute("UPDATE accounts SET uuid=upper(uuid)");
        }
        store = new CreditStore(file);
        assertEquals(1, store.recoverSessions()); assertEquals(0, store.recoverSessions());
        assertEquals(legacy, store.findName("Legacy").orElseThrow());
        assertEquals(9_000, store.account(legacy).available()); assertEquals(1_000, store.account(legacy).used());
        assertEquals(72_000L, store.account(legacy).playtimeTicks());
        store.transfer(legacy, b, 2_000);
        assertEquals(7_000, store.account(legacy).available());
    }

    @Test void caseConflictingLegacyAccountsAreLeftIntactForTheAdministrator() throws Exception {
        UUID legacy = UUID.fromString("abcdefab-1234-4444-9000-aaaa77bbbbcc");
        store.addCredit(legacy, 10_000, "console"); store.close(); store = null;
        Path file = temp.resolve("test.db");
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + file); var sql = c.createStatement()) {
            sql.execute("INSERT INTO accounts(uuid,available) SELECT upper(uuid),1500 FROM accounts");
        }
        assertThrows(SQLException.class, () -> { try (var duplicate = new CreditStore(file)) {} });
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + file); var sql = c.createStatement();
             var rows = sql.executeQuery("SELECT count(*),sum(available) FROM accounts")) {
            assertTrue(rows.next()); assertEquals(2, rows.getInt(1)); assertEquals(11_500, rows.getLong(2));
        }
    }

    @Test void anExternalForeignKeyCannotBeOrphanedByUuidNormalization() throws Exception {
        UUID legacy = UUID.fromString("abcdefab-1234-4444-9000-aaaa77bbbbcc");
        store.addCredit(legacy, 1_000, "console"); store.close(); store = null;
        Path file = temp.resolve("test.db");
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + file); var sql = c.createStatement()) {
            sql.execute("PRAGMA foreign_keys=ON");
            sql.execute("UPDATE accounts SET uuid=upper(uuid)");
            sql.execute("CREATE TABLE external_record(ref TEXT REFERENCES accounts(uuid))");
            sql.execute("INSERT INTO external_record SELECT uuid FROM accounts");
        }
        assertThrows(SQLException.class, () -> { try (var conflicted = new CreditStore(file)) {} });
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + file); var sql = c.createStatement();
             var row = sql.executeQuery("SELECT available FROM accounts JOIN external_record ON ref=uuid")) {
            assertTrue(row.next()); assertEquals(1_000, row.getLong(1));
        }
    }

    @Test void aMalformedLegacyIdentifierCannotResolveToAnotherPlayersUuid() throws Exception {
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve("test.db")); var sql = c.createStatement()) {
            sql.execute("INSERT INTO accounts(uuid,name,available) VALUES ('1-1-1-1-1','Broken',1400)");
            assertEquals("account.unknown", assertThrows(CreditException.class, () -> store.findName("Broken")).key());
            assertEquals(1_000, store.addCredit(a, 1_000, "console").available());
        }
    }
    @AfterEach void close() throws Exception { if (store != null) store.close(); }
    @Test void awardsMustBePositiveAndRespectReservedCredit() throws Exception {
        store.addCredit(a, Amounts.MAX_MILLIS, "test");
        store.reserve(a, token, 60_000);
        assertThrows(CreditException.class, () -> store.addCredit(a, 1, "test"));
        assertThrows(CreditException.class, () -> store.addCredit(a, 0, "test"));
        assertThrows(CreditException.class, () -> store.addCredit(a, -60_000, "test"));
        assertEquals(Amounts.MAX_MILLIS - 60_000, store.account(a).available());
        assertEquals(60_000, store.account(a).reserved());
    }
    @Test void transferIsDurableAndConservesTotal() throws Exception {
        store.addCredit(a, 180_000, "test");
        store.transfer(a, b, 60_000);
        store.close(); store = new CreditStore(temp.resolve("test.db"));
        assertEquals(120_000, store.account(a).available());
        assertEquals(60_000, store.account(b).available());
        assertEquals(60_000, store.account(a).sent());
        assertEquals(60_000, store.account(b).received());
    }
    @Test void insufficientTransferDoesNotCreateRecipientOrChangeBalances() throws Exception {
        store.addCredit(a, 20, "test");
        assertThrows(CreditException.class, () -> store.transfer(a, b, 30));
        assertEquals(20, store.account(a).available());
        assertEquals(0, store.account(b).available());
        assertEquals(0, store.account(a).sent());
    }
    @Test void creditCannotBeSpentTwice() throws Exception {
        store.addCredit(a, 60_000, "test");
        store.transfer(a, b, 60_000);
        assertThrows(CreditException.class, () -> store.transfer(a, b, 60_000));
        assertEquals(60_000, store.account(b).available());
    }
    @Test void invalidTransferAndOverflowRollback() throws Exception {
        store.addCredit(a, 100, "test");
        store.addCredit(b, Amounts.MAX_MILLIS, "test");
        assertThrows(CreditException.class, () -> store.transfer(a, b, 1));
        assertThrows(CreditException.class, () -> store.transfer(a, a, 1));
        assertThrows(CreditException.class, () -> store.transfer(a, b, -1));
        assertThrows(CreditException.class, () -> store.transfer(a, b, 0));
        assertEquals(100, store.account(a).available());
    }
    @Test void reservationCannotBeTransferredAndUnusedTimeIsReturned() throws Exception {
        store.addCredit(a, 120_000, "test");
        assertEquals(60_000, store.reserve(a, token, 60_000));
        assertThrows(CreditException.class, () -> store.transfer(a, b, 60_001));
        store.checkpoint(a, token, 50_000, false);
        store.checkpoint(a, token, 45_000, true);
        assertEquals(105_000, store.account(a).available());
        assertEquals(15_000, store.account(a).used());
        assertEquals(0, store.account(a).reserved());
    }
    @Test void statsNeverDoubleCountASavedCheckpointOrApplyAClosedSessionsSampleToANewFlight() throws Exception {
        store.addCredit(a, 120_000, "test");
        store.reserve(a, token, 60_000);
        var sample = new CreditStore.Checkpoint(a, token, 48_000, false);
        store.checkpoint(a, token, 50_000, false);
        assertEquals(12_000, store.flightStats(a, sample).used());
        store.checkpoint(a, token, 48_000, false);
        assertEquals(12_000, store.flightStats(a, sample).used());
        store.checkpoint(a, token, 46_000, true);
        assertEquals(14_000, store.flightStats(a, sample).used());
        store.reserve(a, UUID.randomUUID(), 90_000);
        var stats = store.flightStats(a, sample);
        assertEquals(14_000, stats.used());
        assertEquals(16_000, stats.available());
    }
    @Test void zeroCannotReserveTheWholeBalance() throws Exception {
        store.addCredit(a, 180_000, "test");
        assertThrows(CreditException.class, () -> store.reserve(a, token, 0));
        assertEquals(180_000, store.account(a).available());
        assertEquals(0, store.account(a).reserved());
    }
    @Test void crashRecoveryRefundsOnlyPersistedRemainingOnce() throws Exception {
        store.addCredit(a, 60_000, "test"); store.reserve(a, token, 60_000);
        store.checkpoint(a, token, 50_000, false);
        store.close(); store = new CreditStore(temp.resolve("test.db"));
        assertEquals(1, store.recoverSessions());
        assertEquals(0, store.recoverSessions());
        assertEquals(50_000, store.account(a).available());
        assertEquals(10_000, store.account(a).used());
    }
    @Test void staleOrIncreasingCheckpointIsRejected() throws Exception {
        store.addCredit(a, 100, "test"); store.reserve(a, token, 100);
        store.checkpoint(a, token, 40, false);
        assertThrows(SQLException.class, () -> store.checkpoint(a, token, 60, false));
        assertEquals(60, store.account(a).used());
    }
    @Test void failedSecondTransferUpdateRollsBackFirstUpdate() throws Exception {
        store.addCredit(a, 120_000, "test");
        store.observe(b, "Recipient", null);
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve("test.db")); Statement s = c.createStatement()) {
            s.execute("CREATE TRIGGER fail_recipient BEFORE UPDATE ON accounts WHEN NEW.uuid='" + b + "' BEGIN SELECT RAISE(ABORT,'simulated disk failure'); END");
        }
        assertThrows(SQLException.class, () -> store.transfer(a, b, 60_000));
        assertEquals(120_000, store.account(a).available());
        assertEquals(0, store.account(a).sent());
        assertEquals(0, store.account(b).available());
    }
    @Test void ptmSnapshotPreservesTicksAndNullableMissingData() throws Exception {
        assertNull(store.account(a).playtimeTicks());
        store.observe(a, "TestPlayer", 72_000L);
        store.observe(a, "NewName", null);
        assertEquals(72_000L, store.account(a).playtimeTicks());
        assertEquals(a, store.findName("newname").orElseThrow());
        assertTrue(store.findName("testplayer").isEmpty());
    }
    @Test void duplicateAndStaleSettlementsCannotRefundANewerSession() throws Exception {
        store.addCredit(a, 60_000, "test");
        store.reserve(a, token, 60_000);
        store.checkpoint(a, token, 50_000, true);
        UUID newer = UUID.randomUUID();
        store.reserve(a, newer, 30_000);
        store.checkpoint(a, token, 50_000, true);
        store.releaseReservation(a, token);
        assertEquals(20_000, store.account(a).available());
        assertEquals(30_000, store.account(a).reserved());
        assertEquals(10_000, store.account(a).used());
        store.releaseReservation(a, newer);
        store.releaseReservation(a, newer);
        assertEquals(50_000, store.account(a).available());
    }
    @Test void batchFailureRollsBackEveryPlayer() throws Exception {
        store.addCredit(a, 100, "test"); store.addCredit(b, 100, "test");
        store.reserve(a, token, 100); store.reserve(b, token, 100);
        assertThrows(SQLException.class, () -> store.checkpointAll(List.of(
                new CreditStore.Checkpoint(a, token, 50, false),
                new CreditStore.Checkpoint(b, token, 101, false))));
        assertEquals(100, store.account(a).reserved());
        assertEquals(0, store.account(a).used());
    }
    @Test void exhaustedButNotClosedSessionStillOwnsItsReservation() throws Exception {
        store.addCredit(a, 100, "test"); store.reserve(a, token, 50);
        store.checkpoint(a, token, 0, false);
        assertThrows(CreditException.class, () -> store.reserve(a, UUID.randomUUID(), 50));
        store.checkpoint(a, token, 0, true);
        assertEquals(50, store.reserve(a, UUID.randomUUID(), 50));
    }
    @Test void oneDatabaseCannotBeOpenedByTwoPluginInstances() throws Exception {
        assertThrows(Exception.class, () -> new CreditStore(temp.resolve("test.db")));
        store.addCredit(a, 100, "test");
        assertEquals(100, store.account(a).available());
    }
    @Test void schemaOneUpgradePreservesMoneyAndRecoversReservation() throws Exception {
        store.close(); store = null;
        Path old = temp.resolve("v1.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + old); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE accounts(uuid TEXT PRIMARY KEY,name TEXT,available INTEGER NOT NULL DEFAULT 0,reserved INTEGER NOT NULL DEFAULT 0,used INTEGER NOT NULL DEFAULT 0,sent INTEGER NOT NULL DEFAULT 0,received INTEGER NOT NULL DEFAULT 0,ptm_ticks INTEGER,ptm_snapshot_at INTEGER)");
            s.execute("INSERT INTO accounts(uuid,available,reserved,used,ptm_ticks,ptm_snapshot_at) VALUES ('" + a + "',1000,500,200,72000,1234)");
            s.execute("PRAGMA user_version=1");
        }
        store = new CreditStore(old);
        assertEquals(1, store.recoverSessions());
        assertEquals(1500, store.account(a).available());
        assertEquals(200, store.account(a).used());
        assertEquals(72_000L, store.account(a).playtimeTicks());
        assertEquals(0, store.recoverSessions());
        assertEquals(100, store.reserve(a, token, 100));
    }
    @Test void alreadyNamedLegacyAccountsCanReceiveAwardsAndTransfers() throws Exception {
        Path old = temp.resolve("known-accounts.db");
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + old); var st = db.createStatement()) {
            st.execute("CREATE TABLE accounts(uuid TEXT PRIMARY KEY,name TEXT NOT NULL,available INTEGER,reserved INTEGER,used INTEGER,sent INTEGER,received INTEGER,ptm_ticks INTEGER,ptm_snapshot_at INTEGER)");
            st.execute("INSERT INTO accounts VALUES('" + a + "','Alpha',1000,0,2,3,4,500,800),('" + b + "','Beta',100,0,5,6,7,600,900)");
            st.execute("PRAGMA user_version=1");
        }
        try (var legacy = new CreditStore(old)) {
            legacy.addCredit(b, 250, "test"); legacy.transfer(a, b, 400);
            assertEquals(new CreditStore.Account(a, "Alpha", 600, 0, 2, 403, 4, 500L, 800L), legacy.account(a));
            assertEquals(new CreditStore.Account(b, "Beta", 750, 0, 5, 6, 407, 600L, 900L), legacy.account(b));
        }
    }

    @Test void aConcurrentSchemaUpgradeCannotBeDowngradedByAWaitingStartup() throws Exception {
        Path file = temp.resolve("test.db");
        store.addCredit(a, 1_345, "test"); store.close(); store = null;
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + file); var sql = db.createStatement()) {
            sql.execute("PRAGMA user_version=1"); sql.execute("BEGIN IMMEDIATE");
            sql.execute("PRAGMA user_version=99");
            var result = new java.util.concurrent.FutureTask<>(() -> {
                try (var opened = new CreditStore(file)) { return ""; }
                catch (SQLException error) { return error.getMessage(); }
            });
            Thread opener = Thread.ofPlatform().start(result);
            try {
                long start = System.nanoTime();
                while (Arrays.stream(opener.getStackTrace()).noneMatch(frame ->
                        frame.getClassName().equals(CreditStore.class.getName()) && frame.getMethodName().equals("transaction"))) {
                    assertTrue(opener.isAlive() && System.nanoTime() - start < 3_000_000_000L, "Waiting for the migration writer");
                    Thread.sleep(2);
                }
                sql.execute("COMMIT");
                assertTrue(result.get(5, java.util.concurrent.TimeUnit.SECONDS).contains("99"));
                try (var version = sql.executeQuery("PRAGMA user_version")) { assertTrue(version.next()); assertEquals(99, version.getInt(1)); }
                try (var row = sql.executeQuery("SELECT available FROM accounts")) { assertTrue(row.next()); assertEquals(1_345, row.getLong(1)); }
            } finally {
                if (opener.isAlive()) { try { sql.execute("ROLLBACK"); } catch (SQLException ignored) {} }
                opener.join(6_000);
            }
        }
    }

    @Test void observationsUpdateExistingLegacyRowsWithoutInsertingThroughExtraRequiredColumns() throws Exception {
        Path file = temp.resolve("legacy-observations.db");
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + file); var sql = db.createStatement()) {
            sql.execute("CREATE TABLE accounts(uuid TEXT PRIMARY KEY,name TEXT,available INTEGER,reserved INTEGER,used INTEGER,sent INTEGER,received INTEGER,ptm_ticks INTEGER,ptm_snapshot_at INTEGER,server_tag TEXT NOT NULL)");
            sql.execute("INSERT INTO accounts VALUES('" + a + "','First',860,140,30,20,10,350,500,'retain')");
            sql.execute("PRAGMA user_version=1");
        }
        try (var legacy = new CreditStore(file)) {
            legacy.observeAll(List.of(new CreditStore.Observation(a, "Renamed", 711L), new CreditStore.Observation(a, "Latest", null)));
            assertThrows(SQLException.class, () -> legacy.observeAll(List.of(
                    new CreditStore.Observation(a, "Incomplete", 999L), new CreditStore.Observation(b, "New", 111L))));
            assertNull(legacy.account(b).name());
            var account = legacy.account(a);
            assertEquals("Latest", account.name()); assertEquals(711L, account.playtimeTicks());
            assertEquals(860, account.available()); assertEquals(140, account.reserved());
            assertEquals(30, account.used()); assertEquals(20, account.sent()); assertEquals(10, account.received());
        }
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + file); var st = db.createStatement();
             var row = st.executeQuery("SELECT server_tag FROM accounts")) {
            assertTrue(row.next()); assertEquals("retain", row.getString(1)); assertFalse(row.next());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.NullAndEmptySource
    @org.junit.jupiter.params.provider.ValueSource(strings = {"  "})
    void aPartialObservationKeepsTheLastKnownPlayerName(String missing) throws Exception {
        store.observe(a, "Known", 100L);
        store.addCredit(a, 500, "console");
        store.observe(a, missing, 200L);
        assertEquals("Known", store.account(a).name());
        assertEquals(a, store.findName("Known").orElseThrow());
        assertEquals(200L, store.account(a).playtimeTicks());
        assertEquals(500, store.account(a).available());
    }

    @Test void mixedFirstSightingsAndRenamesRespectTheOriginalOrderOfTheBatch() throws Exception {
        store.observe(a, "Old", 5L);
        store.observeAll(List.of(new CreditStore.Observation(b, "New", 8L),
                new CreditStore.Observation(a, "Old", null), new CreditStore.Observation(b, "Renamed", null),
                new CreditStore.Observation(a, "Last", 9L), new CreditStore.Observation(b, null, 10L)));
        assertEquals("Last", store.account(a).name()); assertEquals(9L, store.account(a).playtimeTicks());
        assertEquals("Renamed", store.account(b).name()); assertEquals(10L, store.account(b).playtimeTicks());
    }

    @Test void repeatedAccountLookupsSeeExternalCommitsAndSchemaChangesWithoutMixingPlayers() throws Exception {
        store.addCredit(a, 6_000, "test"); store.observe(a, "First", 42L);
        assertEquals(6_000, store.account(a).available()); assertNull(store.account(b).name());
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve("test.db")); var ddl = db.createStatement()) {
            ddl.execute("ALTER TABLE accounts ADD COLUMN server_metadata BLOB");
            try (var set = db.prepareStatement("UPDATE accounts SET name=?,server_metadata=zeroblob(65536) WHERE uuid=?")) {
                set.setString(1, "Latest"); set.setString(2, a.toString()); assertEquals(1, set.executeUpdate());
            }
            store.addCredit(b, 9_000, "test");
            assertEquals(6_000, store.account(a).available()); assertEquals("Latest", store.account(a).name());
            assertNull(store.account(b).name()); assertEquals(9_000, store.account(b).available());
            assertEquals(42L, store.account(a).playtimeTicks());
        }
    }

    @Test void unavailablePlaytimeWritesOnlyActualNameChangesOnAnExistingAccount() throws Exception {
        store.observe(a, "Known", 200L);
        store.addCredit(a, 5_000, "console");
        store.reserve(a, token, 2_000);
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve("test.db")); var trace = db.createStatement()) {
            trace.execute("CREATE TABLE profile_writes(name TEXT)");
            trace.execute("CREATE TRIGGER count_refresh AFTER UPDATE OF name,ptm_ticks ON accounts "
                    + "BEGIN INSERT INTO profile_writes VALUES(NEW.name); END");
            store.observeAll(List.of(new CreditStore.Observation(a, "Known", null),
                    new CreditStore.Observation(a, null, null), new CreditStore.Observation(a, "Renamed", null),
                    new CreditStore.Observation(a, "Renamed", -1L), new CreditStore.Observation(a, "", null)));
            try (var changes = trace.executeQuery("SELECT name FROM profile_writes")) {
                assertTrue(changes.next()); assertEquals("Renamed", changes.getString(1)); assertFalse(changes.next());
            }
        }
        var account = store.account(a);
        assertEquals(200L, account.playtimeTicks()); assertEquals(3_000, account.available()); assertEquals(2_000, account.reserved());
        store.checkpoint(a, token, 1_750, true);
        assertEquals(250, store.account(a).used()); assertEquals(4_750, store.account(a).available());
    }

    @Test void failedOpenReleasesTheFileLock() throws Exception {
        Path bad = temp.resolve("future.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + bad); Statement s = c.createStatement()) { s.execute("PRAGMA user_version=99"); }
        assertThrows(SQLException.class, () -> new CreditStore(bad));
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + bad); Statement s = c.createStatement()) { s.execute("PRAGMA user_version=0"); }
        try (CreditStore reopened = new CreditStore(bad)) { assertEquals(0, reopened.account(a).available()); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"", " DEFAULT 250"})
    void newAccountsInOldTablesAlwaysStartWithZeroCounters(String historicalDefault) throws Exception {
        Path old = temp.resolve("old-defaults.db");
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + old); var st = db.createStatement()) {
            String columns = List.of("available", "reserved", "used", "sent", "received").stream()
                    .map(name -> name + " INTEGER" + historicalDefault).collect(java.util.stream.Collectors.joining(","));
            st.execute("CREATE TABLE accounts(uuid TEXT PRIMARY KEY, name TEXT," + columns + ",ptm_ticks INTEGER, ptm_snapshot_at INTEGER)");
            st.execute("INSERT INTO accounts VALUES('" + a + "','Known',1900,100,200,30,40,7,8)");
            st.execute("PRAGMA user_version=1");
        }
        var seen = UUID.randomUUID();
        var gifted = UUID.randomUUID();
        try (var legacy = new CreditStore(old)) {
            assertEquals(1, legacy.recoverSessions());
            assertEquals(500, legacy.addCredit(b, 500, "console").available());
            legacy.observe(seen, "NewPlayer", 12L);
            legacy.transfer(a, gifted, 80);
            assertEquals(0, legacy.account(seen).available());
            assertEquals(80, legacy.account(gifted).available());
            assertEquals(80, legacy.account(gifted).received());
        }
        try (var reopened = new CreditStore(old)) {
            assertEquals(0, reopened.recoverSessions());
            assertEquals(1_920, reopened.account(a).available());
            assertEquals(200, reopened.account(a).used());
            for (UUID id : List.of(b, seen, gifted)) {
                assertEquals(0, reopened.account(id).reserved());
                assertEquals(0, reopened.account(id).used());
                assertEquals(0, reopened.account(id).sent());
            }
        }
    }

    @Test void anIncompleteLegacyIdentityUpgradeLeavesEveryOriginalAccountIntact() throws Exception {
        UUID upper = UUID.fromString("aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee");
        Path file = temp.resolve("test.db");
        store.addCredit(upper, 12_000, "console");
        store.close(); store = null;
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + file); var st = db.createStatement()) {
            st.execute("UPDATE accounts SET uuid=upper(uuid)");
            st.execute("CREATE TRIGGER hold_original_id BEFORE UPDATE OF uuid ON accounts BEGIN SELECT RAISE(IGNORE); END");
        }
        assertThrows(SQLException.class, () -> { try (var ignored = new CreditStore(file)) {} });
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + file); var st = db.createStatement();
             var rows = st.executeQuery("SELECT uuid,available FROM accounts")) {
            assertTrue(rows.next()); assertEquals(upper.toString().toUpperCase(Locale.ROOT), rows.getString(1));
            assertEquals(12_000, rows.getLong(2)); assertFalse(rows.next());
        }
    }

    @Test void theAuditStatementCanBeReusedAfterARolledBackOperation() throws Exception {
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve("test.db")); var st = db.createStatement()) {
            st.execute("CREATE TRIGGER hold_audit BEFORE INSERT ON audit BEGIN SELECT RAISE(ABORT,'pending maintenance'); END");
            assertThrows(SQLException.class, () -> store.addCredit(a, 1_000, "console"));
            assertEquals(0, store.account(a).available());
            st.execute("DROP TRIGGER hold_audit");
            store.addCredit(a, 3_000, "console");
            assertEquals(3_000, store.account(a).available());
            try (var rows = st.executeQuery("SELECT count(*),sum(amount) FROM audit")) {
                assertTrue(rows.next()); assertEquals(1, rows.getInt(1)); assertEquals(3_000, rows.getLong(2));
            }
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"INSERT", "UPDATE"})
    void anUnwrittenProfileRollsBackEveryObservationInTheBatch(String operation) throws Exception {
        store.observe(a, "OldA", 500L);
        if (operation.equals("UPDATE")) store.observe(b, "OldB", 120L);
        store.addCredit(a, 5_000, "console");
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve("test.db")); var sql = db.createStatement()) {
            sql.execute("CREATE TRIGGER ignore_sample BEFORE " + operation + " ON accounts WHEN NEW.uuid='" + b
                    + "' BEGIN SELECT RAISE(IGNORE); END");
            assertThrows(SQLException.class, () -> store.observeAll(List.of(
                    new CreditStore.Observation(a, "NewA", 700L), new CreditStore.Observation(b, "NewB", 190L))));
        }
        assertEquals("OldA", store.account(a).name()); assertEquals(500L, store.account(a).playtimeTicks());
        assertEquals(5_000, store.account(a).available());
        assertEquals(operation.equals("UPDATE") ? "OldB" : null, store.account(b).name());
    }

    @Test void aCaseOnlyRenameIsRecordedEvenOnALegacyCaseInsensitiveColumn() throws Exception {
        Path file = temp.resolve("case.db");
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + file); var sql = db.createStatement()) {
            sql.execute("CREATE TABLE accounts(uuid TEXT PRIMARY KEY,name TEXT COLLATE NOCASE,available INTEGER,reserved INTEGER,used INTEGER,sent INTEGER,received INTEGER,ptm_ticks INTEGER,ptm_snapshot_at INTEGER)");
            sql.execute("INSERT INTO accounts VALUES('" + a + "','PLAYER',2000,0,700,0,0,300,7000)");
            sql.execute("PRAGMA user_version=1");
        }
        try (var legacy = new CreditStore(file)) {
            legacy.observe(a, "Player", null);
            assertEquals("Player", legacy.account(a).name()); assertEquals(a, legacy.findName("PLAYER").orElseThrow());
            assertEquals(2_000, legacy.account(a).available()); assertEquals(700, legacy.account(a).used());
        }
    }

    @Test void anIncompleteOrNegativeDisplaySnapshotCannotDistortStoredUsage() throws Exception {
        store.addCredit(a, 8_000, "console"); store.reserve(a, token, 5_000); store.checkpoint(a, token, 4_000, false);
        for (var sample : List.of(new CreditStore.Checkpoint(a, null, 1, false),
                new CreditStore.Checkpoint(a, token, -1, false), new CreditStore.Checkpoint(a, token, Long.MIN_VALUE, false))) {
            assertEquals(new CreditStore.FlightStats(null, 3_000, 1_000), store.flightStats(a, sample));
        }
        store.observe(a, "First", null); store.observe(b, "Second", null);
        assertEquals(2_000, store.flightStats(a, new CreditStore.Checkpoint(a, token, 3_000, false)).used());
        assertEquals("Second", store.flightStats(b, null).name()); assertEquals(b, store.findName("second").orElseThrow());
        assertTrue(store.findName("absent").isEmpty()); assertEquals(a, store.findName("FIRST").orElseThrow());
    }

    @Test void aBatchRecordsEachFinishedPlayersExactRefundOnceAndInOrder() throws Exception {
        UUID second = UUID.randomUUID();
        store.addCredit(a, 5_000, "console"); store.addCredit(b, 3_000, "console");
        store.reserve(a, token, 4_000); store.reserve(b, second, 2_000);
        var batch = List.of(new CreditStore.Checkpoint(a, token, 3_200, false),
                new CreditStore.Checkpoint(b, second, 0, true), new CreditStore.Checkpoint(a, token, 2_800, true));
        store.checkpointAll(batch); store.checkpointAll(batch);
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve("test.db")); var sql = db.createStatement();
             var rows = sql.executeQuery("SELECT actor,target,amount FROM audit WHERE kind='SESSION_END_REFUND' ORDER BY id")) {
            assertTrue(rows.next()); assertEquals(b.toString(), rows.getString(1)); assertEquals(b.toString(), rows.getString(2));
            assertEquals(0, rows.getLong(3));
            assertTrue(rows.next()); assertEquals(a.toString(), rows.getString(1)); assertEquals(a.toString(), rows.getString(2));
            assertEquals(2_800, rows.getLong(3)); assertFalse(rows.next());
        }
        assertEquals(3_800, store.account(a).available()); assertEquals(2_000, store.account(b).used());
    }

    @Test void rejectingAnOtherwiseValidReservationIsAWriteFailureAndRestoresTheOriginalAccount() throws Exception {
        store.addCredit(a, 6_000, "admin");
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve("test.db")); var sql = db.createStatement()) {
            sql.execute("CREATE TRIGGER unavailable BEFORE UPDATE OF reserved ON accounts BEGIN SELECT RAISE(IGNORE); END");
            assertThrows(SQLException.class, () -> store.reserve(a, token, 3_000));
            try (var rows = sql.executeQuery("SELECT count(*) FROM audit WHERE kind='RESERVE'")) {
                assertTrue(rows.next()); assertEquals(0, rows.getInt(1));
            }
            assertEquals(6_000, store.account(a).available()); assertEquals(0, store.account(a).reserved());
            sql.execute("DROP TRIGGER unavailable");
            assertEquals(3_000, store.reserve(a, token, 3_000));
            assertEquals("flight.startPending", assertThrows(CreditException.class, () -> store.reserve(a, UUID.randomUUID(), 1)).key());
        }
    }

    @Test void theBalanceLimitIncludesAReservationWhenAnAwardIsAtTheBoundary() throws Exception {
        store.addCredit(a, Amounts.MAX_MILLIS - 2, "admin"); store.reserve(a, token, 10_000);
        store.addCredit(a, 2, "console");
        assertEquals("amount.balanceLimit", assertThrows(CreditException.class, () -> store.addCredit(a, 1, "console")).key());
        store.checkpoint(a, token, 9_000, true);
        assertEquals(Amounts.MAX_MILLIS - 1_000, store.account(a).available());
        assertEquals(1_000, store.account(a).used());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"history", "capacity", "receivedLimit"})
    void aTransferUsesTheRecipientsCommittedValuesAtTheInstantOfItsCredit(String caseName) throws Exception {
        store.addCredit(a, 100, "console"); store.addCredit(b, 1, "console");
        String change = switch (caseName) {
            case "history" -> "received=received+7";
            case "capacity" -> "available=" + Amounts.MAX_MILLIS;
            case "receivedLimit" -> "received=" + Long.MAX_VALUE;
            default -> throw new AssertionError(caseName);
        };
        try (var c = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve("test.db")); var sql = c.createStatement()) {
            sql.execute("CREATE TRIGGER sync_recipient AFTER UPDATE OF sent ON accounts BEGIN UPDATE accounts SET "
                    + change + " WHERE uuid='" + b + "'; END");
            if (caseName.equals("history")) {
                store.transfer(a, b, 10);
                assertEquals(17, store.account(b).received());
                assertEquals(11, store.account(b).available());
                assertEquals(90, store.account(a).available());
            } else {
                var denied = assertThrows(CreditException.class, () -> store.transfer(a, b, 10));
                assertEquals(caseName.equals("capacity") ? "amount.balanceLimit" : "account.historyLimit", denied.key());
                assertEquals(100, store.account(a).available());
                assertEquals(0, store.account(a).sent());
                assertEquals(1, store.account(b).available());
                assertEquals(0, store.account(b).received());
                try (var audit = sql.executeQuery("SELECT count(*) FROM audit WHERE kind='TRANSFER'")) {
                    assertTrue(audit.next());
                    assertEquals(0, audit.getInt(1));
                }
            }
        }
    }
}
