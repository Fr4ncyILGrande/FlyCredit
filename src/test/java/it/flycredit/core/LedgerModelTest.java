package it.flycredit.core;

import java.nio.file.Path;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class LedgerModelTest {
    private static final class Model {
        final UUID id;
        UUID session;
        long available, reserved, used, sent, received;
        Model(int index) { id = new UUID(1, index); }
    }

    @Test void mixedOperationsMatchAnIndependentLedgerAcrossRepeatedReopens(@TempDir Path directory) throws Exception {
        var random = new Random(4621);
        var accounts = new Model[24];
        var file = directory.resolve("model.db");
        CreditStore store = new CreditStore(file);
        long issued = 0;
        try {
            for (int i = 0; i < accounts.length; i++) {
                var account = accounts[i] = new Model(i);
                account.available = 20_000;
                store.addCredit(account.id, account.available, "test");
                issued += account.available;
            }
            for (int step = 1; step <= 1_200; step++) {
                int index = random.nextInt(accounts.length);
                Model a = accounts[index], b = accounts[(index + 1 + random.nextInt(accounts.length - 1)) % accounts.length];
                int amount = random.nextInt(9_999) + 1;
                switch (random.nextInt(5)) {
                    case 0 -> {
                        store.addCredit(a.id, amount, "test");
                        a.available += amount; issued += amount;
                    }
                    case 1 -> {
                        if (a.available >= amount) {
                            store.transfer(a.id, b.id, amount);
                            a.available -= amount; a.sent += amount; b.available += amount; b.received += amount;
                        } else {
                            CreditStore current = store;
                            assertThrows(CreditException.class, () -> current.transfer(a.id, b.id, amount));
                        }
                    }
                    case 2 -> {
                        if (a.session == null && a.available >= amount) {
                            a.session = new UUID(2, step);
                            store.reserve(a.id, a.session, amount);
                            a.available -= amount; a.reserved = amount;
                        }
                    }
                    case 3 -> {
                        if (a.session != null) {
                            long spent = Math.min(amount, a.reserved);
                            boolean finish = random.nextBoolean();
                            a.reserved -= spent; a.used += spent;
                            store.checkpoint(a.id, a.session, a.reserved, finish);
                            if (finish) {
                                store.checkpoint(a.id, a.session, a.reserved, true);
                                a.available += a.reserved; a.reserved = 0; a.session = null;
                            }
                        }
                    }
                    case 4 -> {
                        if (a.session != null) {
                            store.releaseReservation(a.id, a.session);
                            store.releaseReservation(a.id, a.session);
                            a.available += a.reserved; a.reserved = 0; a.session = null;
                        }
                    }
                }
                if (step % 150 == 0) {
                    store.close(); store = new CreditStore(file);
                    int expected = 0;
                    for (Model model : accounts) {
                        if (model.session != null) expected++;
                        model.available += model.reserved; model.reserved = 0; model.session = null;
                    }
                    assertEquals(expected, store.recoverSessions()); assertEquals(0, store.recoverSessions());
                }
                if (step % 25 == 0) {
                    long accounted = 0;
                    for (Model model : accounts) {
                        var row = store.account(model.id);
                        assertEquals(model.available, row.available()); assertEquals(model.reserved, row.reserved());
                        assertEquals(model.used, row.used());
                        assertEquals(model.sent, row.sent()); assertEquals(model.received, row.received());
                        accounted += row.available() + row.reserved() + row.used();
                    }
                    assertEquals(issued, accounted);
                }
            }
        } finally { store.close(); }
    }
}
