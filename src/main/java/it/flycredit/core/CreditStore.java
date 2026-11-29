package it.flycredit.core;

import java.nio.file.*;
import java.nio.channels.*;
import java.sql.*;
import java.util.*;

/** All calls are confined to one database worker. SQLite commits each money operation atomically. */
public final class CreditStore implements AutoCloseable {
    private Connection db;
    private PreparedStatement auditEntry;
    private PreparedStatement sessionEndEntry;
    private PreparedStatement saveCheckpoint;
    private PreparedStatement readAccount;
    private PreparedStatement awardCredit;
    private PreparedStatement reserveCredit;
    private PreparedStatement transferOut;
    private PreparedStatement transferIn;
    private PreparedStatement readFlightStats;
    private PreparedStatement readName;
    private PreparedStatement refreshObservation;
    private PreparedStatement readObservation;
    private PreparedStatement insertObservation;
    private FileChannel lockFile;
    private FileLock lock;
    private String ownerKey;
    private final String ownerToken = UUID.randomUUID().toString();
    public record Account(UUID uuid, String name, long available, long reserved, long used,
                          long sent, long received, Long playtimeTicks, Long playtimeSnapshotAt) {}
    public record Checkpoint(UUID player, UUID session, long remaining, boolean finish) {}
    public record FlightStats(String name, long available, long used) {}
    public record Observation(UUID player, String name, Long ticks) {}
    @FunctionalInterface private interface SqlWork<T> { T run() throws SQLException; }

    public CreditStore(Path file) throws Exception {
        Path directory = Files.createDirectories(file.toAbsolutePath().getParent()).toRealPath();
        Path databaseFile = Files.exists(file, LinkOption.NOFOLLOW_LINKS)
                ? file.toRealPath() : directory.resolve(file.getFileName());
        if (Files.exists(databaseFile) && databaseFile.getFileSystem().supportedFileAttributeViews().contains("unix")
                && ((Number) Files.getAttribute(databaseFile, "unix:nlink")).longValue() > 1)
            throw new SQLException("The FlyCredit database has multiple hard links. Use a single database file so SQLite can locate its journal.");
        // POSIX locks are process-wide. Even closing a second descriptor can drop the first one's lock.
        // The JVM guard must be shared by plugin class loaders, including during a reload.
        String key = "it.flycredit.database.owner." + databaseFile;
        if (System.getProperties().putIfAbsent(key, ownerToken) != null)
            throw new SQLException("Another FlyCredit instance already has this database open.");
        ownerKey = key;
        try {
            lockFile = FileChannel.open(databaseFile.resolveSibling(databaseFile.getFileName() + ".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            lock = lockFile.tryLock();
            if (lock == null) throw new SQLException("Another FlyCredit instance already has this database open.");
            Class.forName("org.sqlite.JDBC");
            db = DriverManager.getConnection("jdbc:sqlite:" + databaseFile.toUri().toASCIIString());
            initialize();
            awardCredit = db.prepareStatement(
                    "UPDATE accounts SET available=available+?1 WHERE uuid=?2 AND available<=?3-reserved");
            reserveCredit = db.prepareStatement("""
                    UPDATE accounts SET available=available-?1,reserved=?1,session_id=?2
                    WHERE uuid=?3 AND available>=?1 AND reserved=0 AND session_id IS NULL AND used<=?4
                    """);
            transferOut = db.prepareStatement("""
                    UPDATE accounts SET available=available-?1,sent=sent+?1
                    WHERE uuid=?2 AND available>=?1 AND sent<=9223372036854775807-?1
                    """);
            transferIn = db.prepareStatement("""
                    UPDATE accounts SET available=available+?1,received=received+?1
                    WHERE uuid=?2 AND available<=?3-reserved AND received<=9223372036854775807-?1
                    """);
            readAccount = db.prepareStatement(
                    "SELECT name,available,reserved,used,sent,received,ptm_ticks,ptm_snapshot_at FROM accounts WHERE uuid=?");
            readFlightStats = db.prepareStatement("SELECT name,available,used,reserved,session_id FROM accounts WHERE uuid=?");
            readName = db.prepareStatement("SELECT uuid FROM accounts WHERE name=? COLLATE NOCASE LIMIT 2");
            refreshObservation = db.prepareStatement("""
                    UPDATE accounts SET name=coalesce(?2,name), ptm_ticks=coalesce(?3,ptm_ticks),
                      ptm_snapshot_at=coalesce(?4,ptm_snapshot_at)
                    WHERE uuid=?1 AND ((?2 IS NOT NULL AND name COLLATE BINARY IS NOT ?2) OR ?3 IS NOT NULL)
                    """);
            insertObservation = db.prepareStatement("""
                    INSERT INTO accounts(uuid,name,ptm_ticks,ptm_snapshot_at,available,reserved,used,sent,received,session_id)
                    VALUES (?1,?2,?3,?4,0,0,0,0,0,NULL)
                    """);
            readObservation = db.prepareStatement("SELECT name,ptm_ticks,ptm_snapshot_at FROM accounts WHERE uuid=?");
            auditEntry = db.prepareStatement("INSERT INTO audit(at,kind,actor,target,amount) VALUES (?,?,?,?,?)");
            saveCheckpoint = db.prepareStatement("""
                    UPDATE accounts SET used=used+(reserved-?1),
                      available=available+CASE WHEN ?2 THEN ?1 ELSE 0 END,
                      reserved=CASE WHEN ?2 THEN 0 ELSE ?1 END,
                      session_id=CASE WHEN ?2 THEN NULL ELSE session_id END
                    WHERE uuid=?3 AND session_id=?4 AND ?1 BETWEEN 0 AND reserved
                      AND used<=9223372036854775807-(reserved-?1)
                    """);
            sessionEndEntry = db.prepareStatement(
                    "INSERT INTO audit(at,kind,actor,target,amount) VALUES (?1,'SESSION_END_REFUND',?2,?2,?3)");
        } catch (Exception | Error ex) {
            try { close(); } catch (Exception closeError) { ex.addSuppressed(closeError); }
            throw ex;
        }
    }
    private void initialize() throws SQLException {
        try (Statement s = db.createStatement()) {
            s.execute("PRAGMA busy_timeout=5000");
            s.execute("PRAGMA foreign_keys=ON");
            // EXTRA also syncs the containing directory after a DELETE-journal commit.
            s.execute("PRAGMA synchronous=EXTRA");
            try (ResultSet r = s.executeQuery("PRAGMA quick_check")) {
                if (!r.next() || !r.getString(1).equals("ok")) throw new SQLException("Database integrity check failed");
            }
            supportedVersion(s); // Reject newer formats before changing their journal mode.
            String journal;
            try (ResultSet engine = s.executeQuery("SELECT sqlite_version()")) {
                engine.next();
                journal = journalFor(engine.getString(1));
            }
            try (ResultSet selected = s.executeQuery("PRAGMA journal_mode=" + journal)) {
                if (!selected.next() || !journal.equalsIgnoreCase(selected.getString(1)))
                    throw new SQLException("Could not select SQLite journal mode " + journal + ".");
            }
            transaction(() -> {
                // The schema may have changed while BEGIN IMMEDIATE was waiting for another writer.
                int version = supportedVersion(s);
                if (version < 2) {
                    boolean newDatabase;
                    try (ResultSet tables = s.executeQuery("SELECT 1 FROM sqlite_schema WHERE type='table' AND name NOT LIKE 'sqlite_%' LIMIT 1")) {
                        newDatabase = !tables.next();
                    }
                    if (version == 0 && newDatabase)
                        s.execute("CREATE TABLE accounts (uuid TEXT PRIMARY KEY, name TEXT, available INTEGER NOT NULL DEFAULT 0 CHECK(available>=0), reserved INTEGER NOT NULL DEFAULT 0 CHECK(reserved>=0), used INTEGER NOT NULL DEFAULT 0 CHECK(used>=0), sent INTEGER NOT NULL DEFAULT 0 CHECK(sent>=0), received INTEGER NOT NULL DEFAULT 0 CHECK(received>=0), ptm_ticks INTEGER, ptm_snapshot_at INTEGER, session_id TEXT)");
                    boolean hasSession;
                    try (ResultSet column = s.executeQuery("SELECT 1 FROM pragma_table_info('accounts') WHERE name='session_id' COLLATE NOCASE")) {
                        hasSession = column.next();
                    }
                    if (!hasSession) s.execute("ALTER TABLE accounts ADD COLUMN session_id TEXT");
                    s.execute("CREATE TABLE IF NOT EXISTS audit (id INTEGER PRIMARY KEY AUTOINCREMENT, at INTEGER NOT NULL, kind TEXT NOT NULL, actor TEXT, target TEXT, amount INTEGER NOT NULL)");
                }
                s.executeQuery("SELECT uuid,name,ptm_ticks,ptm_snapshot_at,session_id FROM accounts LIMIT 0").close();
                s.executeQuery("SELECT id,at,kind,actor,target,amount FROM audit LIMIT 0").close();
                // Preparing the upsert verifies the unique UUID constraint without inserting any data.
                s.executeQuery("EXPLAIN INSERT INTO accounts(uuid) VALUES(NULL) ON CONFLICT(uuid) DO NOTHING").close();
                try (ResultSet r = s.executeQuery("SELECT 1 FROM accounts WHERE typeof(available)<>'integer' OR typeof(reserved)<>'integer' OR typeof(used)<>'integer' OR typeof(sent)<>'integer' OR typeof(received)<>'integer' OR available<0 OR reserved<0 OR used<0 OR sent<0 OR received<0 OR reserved>" + Amounts.MAX_MILLIS + " OR available>" + Amounts.MAX_MILLIS + "-reserved LIMIT 1")) {
                    if (r.next()) throw new SQLException("Invalid account balances. Check the database before starting FlyCredit.");
                }
                // Java writes canonical UUIDs. Normalize only valid legacy spellings in this transaction.
                // A collision with another account aborts startup; the original balances are never merged.
                String legacyIds = """
                        typeof(uuid)='text' AND length(uuid)=36 AND uuid GLOB '*[A-F]*'
                          AND substr(uuid,9,1)='-' AND substr(uuid,14,1)='-'
                          AND substr(uuid,19,1)='-' AND substr(uuid,24,1)='-'
                          AND length(replace(uuid,'-',''))=32 AND replace(uuid,'-','') NOT GLOB '*[^0-9a-fA-F]*'
                        """;
                String outstanding = "SELECT 1 FROM accounts WHERE " + legacyIds + " LIMIT 1";
                if (hasRows(s, outstanding)) {
                    s.executeUpdate("UPDATE OR ABORT accounts SET uuid=lower(uuid) WHERE " + legacyIds);
                    if (hasRows(s, outstanding)) throw new SQLException("Could not normalize every legacy account identifier.");
                }
                s.execute("CREATE INDEX IF NOT EXISTS account_name ON accounts(name COLLATE NOCASE)");
                if (version < 2) s.execute("PRAGMA user_version=2");
                return null;
            });
        }
    }
    private static int supportedVersion(Statement statement) throws SQLException {
        try (var row = statement.executeQuery("PRAGMA user_version")) {
            if (!row.next()) throw new SQLException("SQLite did not return a schema version.");
            int version = row.getInt(1);
            if (version < 0 || version > 2) throw new SQLException("Unsupported FlyCredit database version: " + version);
            return version;
        }
    }

    private static boolean hasRows(Statement statement, String query) throws SQLException {
        try (ResultSet rows = statement.executeQuery(query)) { return rows.next(); }
    }
    // SQLite's WAL-reset fix shipped in 3.51.3 and was backported to two earlier release lines.
    static String journalFor(String version) {
        String[] parts = version.split("\\.", 4);
        int major = Integer.parseInt(parts[0]), minor = Integer.parseInt(parts[1]), patch = Integer.parseInt(parts[2]);
        boolean fixed = major > 3 || major == 3 && (minor > 51 || minor == 51 && patch >= 3
                || minor == 50 && patch >= 7 || minor == 44 && patch >= 6);
        return fixed ? "WAL" : "DELETE";
    }
    private <T> T transaction(SqlWork<T> work) throws SQLException {
        try (Statement control = db.createStatement()) {
            // Acquire the writer before reading balances. A competing writer can then use busy_timeout.
            control.execute("BEGIN IMMEDIATE");
            try {
                T value = work.run();
                control.execute("COMMIT");
                return value;
            } catch (SQLException | RuntimeException | Error ex) {
                try { control.execute("ROLLBACK"); }
                catch (SQLException rollbackError) {
                    ex.addSuppressed(rollbackError);
                    try { db.close(); } catch (SQLException closeError) { ex.addSuppressed(closeError); }
                }
                throw ex;
            }
        }
    }
    private int update(String sql, Object... args) throws SQLException {
        try (PreparedStatement s = db.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i] instanceof UUID ? args[i].toString() : args[i]);
            return s.executeUpdate();
        }
    }
    private int ensure(UUID id) throws SQLException {
        return update("""
                INSERT INTO accounts(uuid,available,reserved,used,sent,received,session_id)
                SELECT ?1,0,0,0,0,0,NULL WHERE NOT EXISTS (SELECT 1 FROM accounts WHERE uuid=?1)
                """, id);
    }
    private void audit(String kind, String actor, UUID target, long amount) throws SQLException {
        auditEntry.setLong(1, System.currentTimeMillis());
        auditEntry.setString(2, kind);
        auditEntry.setString(3, actor);
        auditEntry.setString(4, target.toString());
        auditEntry.setLong(5, amount);
        writeAuditEntry(auditEntry);
    }
    private static void writeAuditEntry(PreparedStatement entry) throws SQLException {
        if (entry.executeUpdate() != 1) throw new SQLException("Could not write the credit operation to the audit log.");
    }
    public Account account(UUID id) throws SQLException {
        readAccount.setString(1, id.toString());
        try (ResultSet r = readAccount.executeQuery()) {
            if (!r.next()) return new Account(id, null, 0, 0, 0, 0, 0, null, null);
            return new Account(id, r.getString("name"), r.getLong("available"), r.getLong("reserved"), r.getLong("used"),
                    r.getLong("sent"), r.getLong("received"), optionalCounter(r, "ptm_ticks"), optionalCounter(r, "ptm_snapshot_at"));
        }
    }
    private static Long optionalCounter(ResultSet row, String column) throws SQLException {
        Object value = row.getObject(column);
        // Legacy optional snapshots must not prevent money operations on an otherwise valid account.
        if (!(value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte)) return null;
        long count = ((Number) value).longValue();
        return count < 0 ? null : count;
    }
    public FlightStats flightStats(UUID player, Checkpoint live) throws SQLException {
        readFlightStats.setString(1, player.toString());
        try (ResultSet row = readFlightStats.executeQuery()) {
            if (!row.next()) return new FlightStats(null, 0, 0);
            long used = row.getLong("used");
            if (live != null && live.session() != null && live.remaining() >= 0 && player.equals(live.player())
                    && live.session().toString().equals(row.getString("session_id"))) {
                // A checkpoint may already include some or all of the sampled flight time.
                long unsaved = Math.max(0, row.getLong("reserved") - live.remaining());
                used = Math.addExact(used, unsaved);
            }
            return new FlightStats(row.getString("name"), row.getLong("available"), used);
        }
    }
    public Optional<UUID> findName(String name) throws SQLException {
        readName.setString(1, name);
        try (ResultSet r = readName.executeQuery()) {
            if (!r.next()) return Optional.empty();
            String stored = r.getString(1);
            if (r.next()) throw new CreditException("account.ambiguous");
            if (stored != null && stored.length() == 36) {
                try {
                    UUID id = UUID.fromString(stored);
                    if (id.toString().equalsIgnoreCase(stored)) return Optional.of(id);
                } catch (IllegalArgumentException ignored) { /* Leave malformed legacy rows untouched. */ }
            }
            throw new CreditException("account.unknown");
        }
    }
    public void observe(UUID id, String name, Long ticks) throws SQLException {
        observeAll(List.of(new Observation(id, name, ticks)));
    }
    public void observeAll(List<Observation> observations) throws SQLException {
        if (observations.isEmpty()) return;
        transaction(() -> {
            long at = System.currentTimeMillis();
            for (Observation o : observations) {
                String id = o.player().toString();
                String name = o.name() == null || o.name().isBlank() ? null : o.name();
                Long ticks = o.ticks() != null && o.ticks() >= 0 ? o.ticks() : null;
                Long observedAt = ticks == null ? null : at;
                bindObservation(refreshObservation, id, name, ticks, observedAt);
                if (refreshObservation.executeUpdate() == 1) continue;
                readObservation.setString(1, id);
                try (var row = readObservation.executeQuery()) {
                    if (row.next()) {
                        // Unchanged profiles need no write. A rejected change must roll back the batch.
                        if ((name != null && !name.equals(row.getString("name")))
                                || (ticks != null && (!ticks.equals(optionalCounter(row, "ptm_ticks"))
                                || !observedAt.equals(optionalCounter(row, "ptm_snapshot_at")))))
                            throw new SQLException("The player observation was not saved.");
                        continue;
                    }
                }
                bindObservation(insertObservation, id, name, ticks, observedAt);
                if (insertObservation.executeUpdate() != 1) throw new SQLException("The new player observation was not saved.");
            }
            return null;
        });
    }
    private static void bindObservation(PreparedStatement statement, String id, String name,
                                        Long ticks, Long at) throws SQLException {
        statement.setString(1, id);
        statement.setString(2, name);
        statement.setObject(3, ticks);
        statement.setObject(4, at);
    }
    private static void validateTotal(long available, long reserved) {
        if (available < 0 || reserved < 0 || available > Amounts.MAX_MILLIS - reserved)
            throw new CreditException("amount.balanceLimit");
    }
    public Account addCredit(UUID id, long amount, String actor) throws SQLException {
        if (amount <= 0 || amount > Amounts.MAX_MILLIS) throw new CreditException("amount.range");
        return transaction(() -> {
            awardCredit.setLong(1, amount);
            awardCredit.setString(2, id.toString());
            awardCredit.setLong(3, Amounts.MAX_MILLIS - amount);
            if (awardCredit.executeUpdate() != 1) {
                if (ensure(id) == 0) {
                    Account prior = account(id);
                    validateTotal(Math.addExact(prior.available(), amount), prior.reserved());
                    throw new SQLException("Could not add credit to the existing account.");
                }
                if (awardCredit.executeUpdate() != 1) throw new SQLException("Could not fund the new account.");
            }
            audit("ADMIN_ADD", actor, id, amount);
            return account(id);
        });
    }
    public void transfer(UUID from, UUID to, long amount) throws SQLException {
        if (from.equals(to)) throw new CreditException("transfer.self");
        if (amount <= 0 || amount > Amounts.MAX_MILLIS) throw new CreditException("amount.invalid");
        transaction(() -> {
            debitTransfer(from, to, amount);
            creditTransfer(to, amount);
            audit("TRANSFER", from.toString(), to, amount);
            return null;
        });
    }
    private void debitTransfer(UUID from, UUID to, long amount) throws SQLException {
        transferOut.setLong(1, amount);
        transferOut.setString(2, from.toString());
        if (transferOut.executeUpdate() == 1) return;
        Account sender = account(from);
        if (sender.available() < amount)
            throw new CreditException("transfer.insufficient", Amounts.format(sender.available()));
        if (sender.sent() > Long.MAX_VALUE - amount) {
            // Keep the existing error priority if both accounts are at their limits.
            Account recipient = account(to);
            validateTotal(Math.addExact(recipient.available(), amount), recipient.reserved());
            throw new CreditException("account.historyLimit");
        }
        throw new SQLException("The outgoing transfer was not written.");
    }
    private void creditTransfer(UUID to, long amount) throws SQLException {
        transferIn.setLong(1, amount);
        transferIn.setString(2, to.toString());
        transferIn.setLong(3, Amounts.MAX_MILLIS - amount);
        if (transferIn.executeUpdate() == 1) return;
        if (ensure(to) == 1 && transferIn.executeUpdate() == 1) return;
        Account recipient = account(to);
        validateTotal(Math.addExact(recipient.available(), amount), recipient.reserved());
        if (recipient.received() > Long.MAX_VALUE - amount) throw new CreditException("account.historyLimit");
        throw new SQLException("The incoming transfer was not written.");
    }
    private boolean sessionMatches(UUID id, UUID token) throws SQLException {
        try (PreparedStatement s = db.prepareStatement("SELECT session_id FROM accounts WHERE uuid=?")) {
            s.setString(1, id.toString());
            try (ResultSet r = s.executeQuery()) { return r.next() && token.toString().equals(r.getString(1)); }
        }
    }
    public long reserve(UUID id, UUID token, long amount) throws SQLException {
        Objects.requireNonNull(token);
        if (amount <= 0 || amount > Amounts.MAX_MILLIS) throw new CreditException("amount.invalid");
        return transaction(() -> {
            String player = id.toString();
            reserveCredit.setLong(1, amount);
            reserveCredit.setString(2, token.toString());
            reserveCredit.setString(3, player);
            reserveCredit.setLong(4, Long.MAX_VALUE - amount);
            if (reserveCredit.executeUpdate() != 1) throw rejectedReservation(player, amount);
            audit("RESERVE", id.toString(), id, amount);
            return amount;
        });
    }
    private CreditException rejectedReservation(String player, long amount) throws SQLException {
        try (var query = db.prepareStatement("SELECT available,reserved,session_id,used FROM accounts WHERE uuid=?")) {
            query.setString(1, player);
            try (var row = query.executeQuery()) {
                if (!row.next()) return new CreditException("flight.insufficient", Amounts.format(0));
                long available = row.getLong("available");
                if (amount > available) return new CreditException("flight.insufficient", Amounts.format(available));
                if (row.getLong("used") > Long.MAX_VALUE - amount) return new CreditException("account.historyLimit");
                if (row.getLong("reserved") != 0 || row.getString("session_id") != null)
                    return new CreditException("flight.startPending");
                throw new SQLException("The flight reservation was not written.");
            }
        }
    }
    public void checkpoint(UUID id, UUID token, long remaining, boolean finish) throws SQLException {
        checkpointAll(List.of(new Checkpoint(id, token, remaining, finish)));
    }
    public void checkpointAll(List<Checkpoint> checkpoints) throws SQLException {
        settle(checkpoints, Map.of());
    }
    public void settle(List<Checkpoint> checkpoints, Map<UUID, UUID> cancellations) throws SQLException {
        if (checkpoints.isEmpty() && cancellations.isEmpty()) return;
        transaction(() -> {
            if (!checkpoints.isEmpty()) writeCheckpoints(checkpoints);
            if (!cancellations.isEmpty()) releasePending(cancellations);
            return null;
        });
    }
    private void writeCheckpoints(List<Checkpoint> checkpoints) throws SQLException {
        for (Checkpoint c : checkpoints) {
            String player = c.player().toString();
            saveCheckpoint.setLong(1, c.remaining());
            saveCheckpoint.setBoolean(2, c.finish());
            saveCheckpoint.setString(3, player);
            saveCheckpoint.setString(4, c.session().toString());
            if (saveCheckpoint.executeUpdate() == 1) {
                if (c.finish()) {
                    sessionEndEntry.setLong(1, System.currentTimeMillis());
                    sessionEndEntry.setString(2, player);
                    sessionEndEntry.setLong(3, c.remaining());
                    writeAuditEntry(sessionEndEntry);
                }
            } else if (sessionMatches(c.player(), c.session())) {
                throw new SQLException("Inconsistent flight checkpoint for " + c.player());
            }
        }
    }
    public void releaseReservation(UUID id, UUID token) throws SQLException {
        settle(List.of(), Map.of(id, token));
    }
    private void releasePending(Map<UUID, UUID> cancellations) throws SQLException {
        String log = "INSERT INTO audit(at,kind,actor,target,amount) SELECT ?, 'SESSION_END_REFUND',uuid,uuid,reserved FROM accounts WHERE uuid=? AND session_id=?";
        String refund = "UPDATE accounts SET available=available+reserved,reserved=0,session_id=NULL WHERE uuid=? AND session_id=?";
        try (PreparedStatement logRow = db.prepareStatement(log); PreparedStatement release = db.prepareStatement(refund)) {
            for (var entry : cancellations.entrySet()) {
                String id = entry.getKey().toString(), token = entry.getValue().toString();
                logRow.setLong(1, System.currentTimeMillis());
                logRow.setString(2, id); logRow.setString(3, token);
                release.setString(1, id); release.setString(2, token);
                int logged = logRow.executeUpdate();
                int released = release.executeUpdate();
                if (logged != released || (released == 0 && sessionMatches(entry.getKey(), entry.getValue())))
                    throw new SQLException("Could not settle the pending reservation for " + id);
            }
        }
    }
    public int recoverSessions() throws SQLException {
        return transaction(() -> {
            String open = "reserved>0 OR session_id IS NOT NULL";
            int recovered = update("UPDATE accounts SET available=available+reserved,reserved=0,session_id=NULL WHERE " + open);
            try (Statement s = db.createStatement(); ResultSet left = s.executeQuery("SELECT 1 FROM accounts WHERE " + open + " LIMIT 1")) {
                if (left.next()) throw new SQLException("Unable to recover all open flight reservations.");
            }
            return recovered;
        });
    }
    @Override public void close() throws Exception {
        try {
            // The connection also closes any remaining statements if an explicit close fails.
            try {
                if (readAccount != null) readAccount.close();
                if (awardCredit != null) awardCredit.close();
                if (reserveCredit != null) reserveCredit.close();
                if (transferOut != null) transferOut.close();
                if (transferIn != null) transferIn.close();
                if (readFlightStats != null) readFlightStats.close();
                if (readName != null) readName.close();
                if (refreshObservation != null) refreshObservation.close();
                if (readObservation != null) readObservation.close();
                if (insertObservation != null) insertObservation.close();
                if (auditEntry != null) auditEntry.close();
                if (sessionEndEntry != null) sessionEndEntry.close();
                if (saveCheckpoint != null) saveCheckpoint.close();
            } finally { if (db != null) db.close(); }
        }
        finally {
            try { if (lock != null && lock.isValid()) lock.release(); }
            finally {
                try { if (lockFile != null) lockFile.close(); }
                finally {
                    if (ownerKey != null) System.getProperties().remove(ownerKey, ownerToken);
                    ownerKey = null;
                }
            }
        }
    }
}
