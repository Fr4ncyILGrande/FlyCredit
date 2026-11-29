package it.flycredit.core;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class CrashRecoveryTest {
    private static final UUID SENDER = new UUID(0, 1), RECIPIENT = new UUID(0, 2);
    @TempDir Path directory;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void abruptProcessExitPreservesTransfersAndRefundsOnlyTheDurableRemainderOnce(boolean interruptWrite) throws Exception {
        Path file = directory.resolve("crash.db");
        assertEquals(23, childExit(Writer.class, file, Boolean.toString(interruptWrite)));
        try (var store = new CreditStore(file)) {
            assertEquals(1, store.recoverSessions());
            assertEquals(0, store.recoverSessions());
            assertEquals(77_000, store.account(SENDER).available());
            assertEquals(3_000, store.account(SENDER).used());
            assertEquals(20_000, store.account(RECIPIENT).available());
            assertEquals(store.account(SENDER).sent(), store.account(RECIPIENT).received());
        }
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + file); var st = db.createStatement();
             var check = st.executeQuery("PRAGMA integrity_check")) {
            assertTrue(check.next()); assertEquals("ok", check.getString(1));
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "debit,false", "credit,false", "audit,false", "committed,false",
            "debit,true", "credit,true", "audit,true", "committed,true"})
    void anAbruptExitDuringTheActualGiftCommitsBothAccountsOrNeither(String phase, boolean known) throws Exception {
        Path file = directory.resolve("interrupted-gift.db");
        assertEquals(47, childExit(InterruptedGift.class, file, phase + "," + known));
        boolean committed = phase.equals("committed");
        try (var store = new CreditStore(file)) {
            var sender = store.account(SENDER);
            var recipient = store.account(RECIPIENT);
            assertEquals(committed ? 80_000 : 100_000, sender.available());
            assertEquals(committed ? 20_000 : 0, sender.sent());
            assertEquals((known ? 3_000 : 0) + sender.sent(), recipient.available());
            assertEquals(sender.sent(), recipient.received());
            assertEquals(0, store.recoverSessions());
        }
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + file); var sql = db.createStatement()) {
            try (var audit = sql.executeQuery("SELECT count(*) FROM audit WHERE kind='TRANSFER'")) {
                assertTrue(audit.next());
                assertEquals(committed ? 1 : 0, audit.getInt(1));
            }
            try (var rows = sql.executeQuery("SELECT count(*) FROM accounts")) {
                assertTrue(rows.next());
                assertEquals(committed || known ? 2 : 1, rows.getInt(1));
            }
            try (var check = sql.executeQuery("PRAGMA integrity_check")) {
                assertTrue(check.next());
                assertEquals("ok", check.getString(1));
            }
        }
    }

    public static class InterruptedGift {
        public static void main(String[] args) throws Exception {
            String[] scenario = args[1].split(",");
            var store = new CreditStore(Path.of(args[0]));
            store.addCredit(SENDER, 100_000, "fixture");
            if (Boolean.parseBoolean(scenario[1])) store.addCredit(RECIPIENT, 3_000, "fixture");
            if (!scenario[0].equals("committed")) {
                String boundary = switch (scenario[0]) {
                    case "debit" -> "AFTER UPDATE OF sent ON accounts";
                    case "credit" -> "AFTER UPDATE OF received ON accounts";
                    case "audit" -> "AFTER INSERT ON audit WHEN NEW.kind='TRANSFER'";
                    default -> throw new IllegalArgumentException(scenario[0]);
                };
                interruptTransactionAt(store, boundary, 47);
                store.transfer(SENDER, RECIPIENT, 20_000);
                throw new AssertionError("The requested transaction boundary did not run.");
            }
            store.transfer(SENDER, RECIPIENT, 20_000);
            Runtime.getRuntime().halt(47);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"checkpoint", "firstAudit", "secondAudit", "release", "committed"})
    void aProcessExitDuringMixedSessionSettlementRecoversTheWholeBatch(String phase) throws Exception {
        Path file = directory.resolve("session-batch.db");
        assertEquals(53, childExit(InterruptedSettlement.class, file, phase));
        boolean committed = phase.equals("committed");
        try (var store = new CreditStore(file)) {
            assertEquals(committed ? 5_000 : 2_000, store.account(SENDER).used());
            assertEquals(committed ? 0 : 18_000, store.account(SENDER).reserved());
            assertEquals(committed ? 0 : 8_000, store.account(RECIPIENT).reserved());
            assertEquals(committed ? 0 : 2, store.recoverSessions());
            assertEquals(0, store.recoverSessions());
            assertEquals(100_000 - store.account(SENDER).used(), store.account(SENDER).available());
            assertEquals(40_000, store.account(RECIPIENT).available());
        }
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + file); var sql = db.createStatement()) {
            try (var r = sql.executeQuery("SELECT count(*),coalesce(sum(amount),0) FROM audit WHERE kind='SESSION_END_REFUND'")) {
                assertTrue(r.next());
                assertEquals(committed ? 2 : 0, r.getInt(1));
                assertEquals(committed ? 23_000 : 0, r.getLong(2));
            }
            try (var check = sql.executeQuery("PRAGMA integrity_check")) {
                assertTrue(check.next()); assertEquals("ok", check.getString(1));
            }
        }
    }

    public static class InterruptedSettlement {
        public static void main(String[] args) throws Exception {
            var store = new CreditStore(Path.of(args[0]));
            var active = new UUID(1, 1);
            var pending = new UUID(1, 2);
            store.addCredit(SENDER, 100_000, "fixture");
            store.addCredit(RECIPIENT, 40_000, "fixture");
            store.reserve(SENDER, active, 20_000);
            store.reserve(RECIPIENT, pending, 8_000);
            store.checkpoint(SENDER, active, 18_000, false);
            if (!args[1].equals("committed")) {
                String boundary = switch (args[1]) {
                    case "checkpoint" -> "AFTER UPDATE OF used ON accounts";
                    case "firstAudit" -> "AFTER INSERT ON audit WHEN NEW.target='" + SENDER + "'";
                    case "secondAudit" -> "AFTER INSERT ON audit WHEN NEW.target='" + RECIPIENT + "'";
                    case "release" -> "AFTER UPDATE OF reserved ON accounts WHEN NEW.uuid='" + RECIPIENT + "'";
                    default -> throw new IllegalArgumentException(args[1]);
                };
                interruptTransactionAt(store, boundary, 53);
            }
            store.settle(java.util.List.of(new CreditStore.Checkpoint(SENDER, active, 15_000, true)),
                    java.util.Map.of(RECIPIENT, pending));
            if (!args[1].equals("committed")) throw new AssertionError("The requested settlement boundary did not run.");
            Runtime.getRuntime().halt(53);
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "new,create", "new,update", "new,audit", "new,commit", "award,update", "award,audit", "award,commit",
            "reserve,update", "reserve,audit", "reserve,commit"})
    void aProcessExitDuringAnAwardOrReservationKeepsTheBalanceAndAuditTogether(String operation, String phase) throws Exception {
        Path file = directory.resolve("credit.db");
        assertEquals(59, childExit(InterruptedCredit.class, file, operation + "," + phase));
        boolean committed = phase.equals("commit");
        boolean reservation = operation.equals("reserve");
        long initial = operation.equals("new") ? 0 : 100_000;
        long delta = committed ? 20_000 : 0;
        try (var store = new CreditStore(file)) {
            var account = store.account(SENDER);
            assertEquals(reservation ? initial - delta : initial + delta, account.available());
            assertEquals(reservation ? delta : 0, account.reserved());
            assertEquals(0, account.used());
            assertEquals(reservation && committed ? 1 : 0, store.recoverSessions());
            assertEquals(0, store.recoverSessions());
        }
        try (var store = new CreditStore(file)) {
            assertEquals(reservation ? initial : initial + delta, store.account(SENDER).available());
            assertEquals(0, store.account(SENDER).reserved());
            assertEquals(0, store.recoverSessions());
        }
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + file); var sql = db.createStatement()) {
            try (var rows = sql.executeQuery("SELECT COUNT(*) FROM accounts")) {
                assertTrue(rows.next()); assertEquals(initial > 0 || committed ? 1 : 0, rows.getInt(1));
            }
            try (var rows = sql.executeQuery("SELECT kind,amount FROM audit WHERE amount=20000")) {
                assertEquals(committed, rows.next());
                if (committed) {
                    assertEquals(reservation ? "RESERVE" : "ADMIN_ADD", rows.getString(1));
                    assertEquals(20_000, rows.getLong(2));
                    assertFalse(rows.next());
                }
            }
            try (var result = sql.executeQuery("PRAGMA integrity_check")) {
                assertTrue(result.next()); assertEquals("ok", result.getString(1));
            }
        }
    }

    public static class InterruptedCredit {
        public static void main(String[] args) throws Exception {
            String[] parts = args[1].split(",");
            String operation = parts[0], phase = parts[1];
            var store = new CreditStore(Path.of(args[0]));
            if (!operation.equals("new")) store.addCredit(SENDER, 100_000, "fixture");
            if (!phase.equals("commit")) {
                String boundary = switch (phase) {
                    case "create" -> "AFTER INSERT ON accounts";
                    case "update" -> "AFTER UPDATE OF available ON accounts";
                    case "audit" -> "AFTER INSERT ON audit";
                    default -> throw new IllegalArgumentException(phase);
                };
                interruptTransactionAt(store, boundary, 59);
            }
            if (operation.equals("reserve")) store.reserve(SENDER, new UUID(3, 4), 20_000);
            else store.addCredit(SENDER, 20_000, "admin");
            if (!phase.equals("commit")) throw new AssertionError("The requested write boundary did not run.");
            Runtime.getRuntime().halt(59);
        }
    }

    private static void interruptTransactionAt(CreditStore store, String boundary, int exit) throws Exception {
        // This hook exists only in a child test JVM and only on its own SQLite connection.
        var field = CreditStore.class.getDeclaredField("db");
        field.setAccessible(true);
        var db = (java.sql.Connection) field.get(store);
        org.sqlite.Function.create(db, "stop_test_process", new org.sqlite.Function() {
            @Override protected void xFunc() { Runtime.getRuntime().halt(exit); }
        });
        try (var sql = db.createStatement()) {
            sql.execute("CREATE TEMP TRIGGER interrupt_write " + boundary + " BEGIN SELECT stop_test_process(); END");
        }
    }

    @Test void aRejectedSecondOpenKeepsTheFirstProcessesExclusiveLock() throws Exception {
        Path file = directory.resolve("owned.db");
        try (var owner = new CreditStore(file)) {
            owner.addCredit(SENDER, 1_000, "console");
            assertThrows(Exception.class, () -> { try (var duplicate = new CreditStore(file)) {} });
            // A server reload can temporarily retain a previous plugin class loader.
            try (var loader = new java.net.URLClassLoader(
                    new java.net.URL[]{CreditStore.class.getProtectionDomain().getCodeSource().getLocation()},
                    ClassLoader.getPlatformClassLoader())) {
                var duplicate = loader.loadClass(CreditStore.class.getName()).getConstructor(Path.class);
                var refused = assertThrows(java.lang.reflect.InvocationTargetException.class, () -> duplicate.newInstance(file));
                assertInstanceOf(java.sql.SQLException.class, refused.getCause());
                assertTrue(refused.getCause().getMessage().contains("already has this database open"));
            }
            assertEquals(31, childExit(LockProbe.class, file, ""));
            assertEquals(1_000, owner.account(SENDER).available());
        }
        assertEquals(0, childExit(LockProbe.class, file, ""));
    }

    private int childExit(Class<?> entry, Path file, String argument) throws Exception {
        String java = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", java).toString(),
                "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"),
                "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                entry.getName(), file.toString(), argument).redirectErrorStream(true)
                .redirectOutput(directory.resolve("child.log").toFile()).start();
        try {
            assertTrue(process.waitFor(15, TimeUnit.SECONDS));
            return process.exitValue();
        } finally { if (process.isAlive()) process.destroyForcibly().waitFor(); }
    }

    public static class LockProbe {
        public static void main(String[] args) throws Exception {
            try (var store = new CreditStore(Path.of(args[0]))) { store.account(SENDER); }
            catch (java.sql.SQLException ex) {
                if (!ex.getMessage().contains("already has this database open")) throw ex;
                System.exit(31);
            }
        }
    }

    public static class Writer {
        public static void main(String[] args) throws Exception {
            var store = new CreditStore(Path.of(args[0]));
            UUID session = UUID.randomUUID();
            store.addCredit(SENDER, 100_000, "console");
            store.transfer(SENDER, RECIPIENT, 20_000);
            store.reserve(SENDER, session, 10_000);
            store.checkpoint(SENDER, session, 7_000, false);
            if (Boolean.parseBoolean(args[1])) {
                var interrupted = DriverManager.getConnection("jdbc:sqlite:" + Path.of(args[0]));
                interrupted.setAutoCommit(false);
                try (var statement = interrupted.createStatement()) {
                    statement.executeUpdate("UPDATE accounts SET available=available+1");
                }
            }
            Runtime.getRuntime().halt(23); // Only the isolated child process exits here.
        }
    }
}
