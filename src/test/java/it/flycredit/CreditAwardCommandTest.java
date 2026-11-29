package it.flycredit;

import java.nio.file.Path;
import java.util.UUID;
import java.util.Locale;
import java.util.List;
import it.flycredit.core.CreditStore;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static it.flycredit.ChatOutput.*;
import java.util.concurrent.TimeUnit;
import org.bukkit.Server;
import org.bukkit.command.Command;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockMakers;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CreditAwardCommandTest {
    @TempDir Path directory;
    final DatabaseWorker database = new DatabaseWorker();
    final FlyCreditPlugin plugin = mock(FlyCreditPlugin.class, withSettings().mockMaker(MockMakers.INLINE));
    final FlyCreditCommands commands = new FlyCreditCommands(plugin);
    final ConsoleCommandSender console = mock(ConsoleCommandSender.class);
    final Command root = mock(Command.class), award = mock(Command.class);
    final Player player = mock(Player.class);
    final UUID id = UUID.randomUUID();

    @BeforeEach void setup() throws Exception {
        database.open(directory.resolve("awards.db"));
        Server server = mock(Server.class);
        when(plugin.getServer()).thenReturn(server);
        when(server.getPlayerExact("Alex")).thenReturn(player);
        when(server.getPlayer(id)).thenReturn(player);
        when(player.getUniqueId()).thenReturn(id);
        when(plugin.database()).thenReturn(database);
        doAnswer(call -> { call.getArgument(0, Runnable.class).run(); return null; }).when(plugin).onMain(any());
        when(console.hasPermission("flycredit.admin")).thenReturn(true);
        when(root.getName()).thenReturn("flycredit");
        when(award.getName()).thenReturn("flycreditadd");
        database.submit(s -> s.addCredit(id, 300_000, "test")).get(3, TimeUnit.SECONDS);
    }

    @AfterEach void close() throws Exception { database.close(); }

    @Test void anOfflineNameAwardKeepsItsPlaceAheadOfTheNextAcceptedRead() throws Exception {
        database.submit(s -> { s.observe(id, "StoredName", null); return null; }).join();
        var gate = new java.util.concurrent.CountDownLatch(1);
        database.critical(s -> { gate.await(3, TimeUnit.SECONDS); return null; });
        try {
            commands.onCommand(console, root, "flycredit", new String[]{"add", "StoredName", "1"});
            var next = database.critical(s -> s.account(id).available());
            gate.countDown();
            assertEquals(360_000L, next.get(3, TimeUnit.SECONDS));
        } finally { gate.countDown(); }
    }

    @Test void aStoredNameReadShowsTheBalanceAtItsOwnPlaceInTheWriterQueue() throws Exception {
        var flights = mock(FlightService.class, withSettings().mockMaker(MockMakers.INLINE));
        when(plugin.flight()).thenReturn(flights);
        when(player.getName()).thenReturn("CurrentName");
        database.submit(s -> { s.observe(id, "OldName", null); return null; }).join();
        var replies = new java.util.concurrent.LinkedBlockingQueue<Runnable>();
        doAnswer(call -> { replies.add(call.getArgument(0, Runnable.class)); return null; }).when(plugin).onMain(any());
        commands.onCommand(console, root, "flycredit", new String[]{"info", "OldName"});
        database.critical(s -> s.addCredit(id, 60_000, "test")).join();
        var first = replies.poll(3, TimeUnit.SECONDS);
        assertNotNull(first); first.run();
        database.critical(s -> null).join();
        Runnable later;
        while ((later = replies.poll()) != null) later.run();
        assertEquals(List.of("FlyCredit » Flight credit for CurrentName", "Available credit  ·  5m 00s",
                "Total flight time used  ·  0s"), plain(capture(console)).lines().toList());
    }

    @Test void lookingUpAPreviousNameIncludesTheCurrentFlightsUncommittedUsage() {
        var flights = mock(FlightService.class, withSettings().mockMaker(MockMakers.INLINE));
        UUID token = UUID.randomUUID();
        when(plugin.flight()).thenReturn(flights);
        when(player.getName()).thenReturn("CurrentName");
        database.submit(s -> { s.observe(id, "PreviousName", null); return s.reserve(id, token, 25_000); }).join();
        when(flights.usageSnapshots()).thenReturn(java.util.Map.of(id, new CreditStore.Checkpoint(id, token, 20_000, false)));
        commands.onCommand(console, root, "flycredit", new String[]{"info", "PreviousName"});
        assertEquals(List.of("FlyCredit » Flight credit for CurrentName", "Available credit  ·  4m 35s",
                "Total flight time used  ·  5s"), plain(capture(console)).lines().toList());
        assertEquals(0, database.submit(s -> s.account(id).used()).join());
    }

    @Test void bothCommandsAddToTheAvailableBalanceDuringAFlight() throws Exception {
        database.submit(s -> s.reserve(id, UUID.randomUUID(), 120_000)).get(3, TimeUnit.SECONDS);
        commands.onCommand(console, root, "flycredit", new String[]{"add", "Alex", "1,54"});
        commands.onCommand(console, award, "flycreditadd", new String[]{id.toString(), "3"});

        var account = database.submit(s -> s.account(id)).get(3, TimeUnit.SECONDS);
        assertEquals(474_000, account.available());
        assertEquals(120_000, account.reserved());
        verify(plugin, timeout(3000)).message(console, "account.balanceChanged", "Alex", "1m 54s", "4m 54s");
        verify(plugin, timeout(3000)).message(player, "account.yourBalance", "3m 00s", "7m 54s");
    }

    @Test void commandsCannotReplaceOrDeductExistingCredit() throws Exception {
        commands.onCommand(console, root, "flycredit", new String[]{"set", "Alex", "1"});
        commands.onCommand(console, root, "flycredit", new String[]{"add", "Alex", "-1"});
        commands.onCommand(console, award, "flycreditadd", new String[]{"Alex", "0"});

        verify(plugin).message(console, "command.unknown", "/flycredit help");
        assertTrue(commands.onTabComplete(console, root, "flycredit", new String[]{"s"}).isEmpty());
        assertEquals(300_000L, database.submit(s -> s.account(id).available()).get(3, TimeUnit.SECONDS));
    }

    @Test void anAdminWhoseAccessChangesDuringNameLookupCannotGrantCredit() {
        var viewer = mock(Player.class); UUID viewerId = UUID.randomUUID();
        when(viewer.getUniqueId()).thenReturn(viewerId);
        when(viewer.hasPermission("flycredit.admin")).thenReturn(true);
        Server server = plugin.getServer();
        when(server.getPlayer(viewerId)).thenReturn(viewer);
        when(server.getPlayerExact("Alex")).thenAnswer(call -> {
            when(viewer.hasPermission("flycredit.admin")).thenReturn(false); return player;
        });
        commands.onCommand(viewer, root, "flycredit", new String[]{"add", "Alex", "1"});
        assertEquals(300_000, database.critical(s -> s.account(id).available()).join());
        verify(plugin).message(viewer, "command.permission");
    }

    @Test void restartingDuringAnAdminLookupCannotGrantCreditFromTheNextDatabase() throws Exception {
        var next = new DatabaseWorker();
        try {
            next.open(directory.resolve("next-awards.db"));
            var server = plugin.getServer();
            when(server.getPlayerExact("Alex")).thenAnswer(call -> {
                when(plugin.database()).thenReturn(next); return player;
            });
            commands.onCommand(console, root, "flycredit", new String[]{"add", "Alex", "1"});
            assertEquals(300_000, database.critical(s -> s.account(id).available()).join());
            assertEquals(0, next.critical(s -> s.account(id).available()).join());
            verify(plugin).message(console, "error.busy");
        } finally { next.close(); }
    }

    @Test void aChatFailureAfterAccessIsRevokedCannotHideAStorageError() throws Exception {
        var db = mock(DatabaseWorker.class, withSettings().mockMaker(MockMakers.INLINE));
        var disk = new java.sql.SQLException("failed to read");
        doReturn(java.util.concurrent.CompletableFuture.failedFuture(disk)).when(db).submit(any());
        when(plugin.database()).thenReturn(db);
        when(plugin.flight()).thenReturn(mock(FlightService.class, withSettings().mockMaker(MockMakers.INLINE)));
        var replies = new java.util.ArrayList<Runnable>();
        doAnswer(call -> { replies.add(call.getArgument(0, Runnable.class)); return null; }).when(plugin).onMain(any());
        commands.onCommand(console, root, "flycredit", new String[]{"info", "Alex"});
        when(console.hasPermission("flycredit.admin")).thenReturn(false);
        doThrow(new IllegalStateException("channel closed")).when(plugin).message(console, "command.permission");
        assertThrows(IllegalStateException.class, () -> replies.getFirst().run());
        verify(plugin).failClosed(disk);
    }

    @Test void grantingCreditStillRequiresTheAdminPermission() throws Exception {
        when(console.hasPermission("flycredit.admin")).thenReturn(false);
        commands.onCommand(console, root, "flycredit", new String[]{"add", "Alex", "2"});
        verify(plugin).message(console, "command.permission");
        assertEquals(300_000L, database.submit(s -> s.account(id).available()).get(3, TimeUnit.SECONDS));
    }
    @ParameterizedTest
    @ValueSource(strings = {"it-IT", "en-GB"})
    void infoShowsExactlyAvailableCreditAndLifetimeUsageDuringFlight(String locale) throws Exception {
        var flights = mock(FlightService.class, withSettings().mockMaker(MockMakers.INLINE));
        when(plugin.flight()).thenReturn(flights);
        when(player.locale()).thenReturn(Locale.forLanguageTag(locale));
        UUID previous = UUID.randomUUID(), current = UUID.randomUUID();
        database.submit(s -> {
            s.observe(id, "Alex", 72_000L);
            s.reserve(id, previous, 60_000);
            s.checkpoint(id, previous, 20_000, true);
            s.reserve(id, current, 90_000);
            s.checkpoint(id, current, 80_000, false);
            return null;
        }).get(3, TimeUnit.SECONDS);
        when(flights.usageSnapshot(id)).thenReturn(new CreditStore.Checkpoint(id, current, 75_000, false));
        commands.onCommand(player, root, "flycredit", new String[]{"info"});
        var panel = capture(player);
        var lines = plain(panel).lines().toList();
        assertEquals(locale.startsWith("it")
                ? List.of("FlyCredit » Il tuo credito di volo", "Credito disponibile  ·  2m 50s",
                        "Tempo totale di volo utilizzato  ·  55s")
                : List.of("FlyCredit » Your flight credit", "Available credit  ·  2m 50s",
                        "Total flight time used  ·  55s"), lines);
        assertNotEquals(part(panel, "2m 50s").color(), part(panel,
                locale.startsWith("it") ? "Credito disponibile" : "Available credit").color());
        assertEquals(50_000L, database.submit(s -> s.account(id).used()).get(3, TimeUnit.SECONDS));
        verify(plugin, never()).playtime();
        verify(plugin, never()).report(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"flycredit", "flycreditinfo"})
    void inspectingAnAccountUsesTheSameTwoRowsThroughBothCommandNames(String name) {
        var flights = mock(FlightService.class, withSettings().mockMaker(MockMakers.INLINE));
        when(plugin.flight()).thenReturn(flights);
        when(player.getName()).thenReturn("Alex");
        when(root.getName()).thenReturn(name);
        String[] args = name.equals("flycredit") ? new String[]{"info", "Alex"} : new String[]{"Alex"};
        commands.onCommand(console, root, name, args);
        assertEquals(List.of("FlyCredit » Flight credit for Alex", "Available credit  ·  5m 00s",
                "Total flight time used  ·  0s"), plain(capture(console)).lines().toList());
    }

    @Test void losingAdminPermissionBeforeTheReplyHidesTheOtherPlayersStatistics() throws Exception {
        var flights = mock(FlightService.class, withSettings().mockMaker(MockMakers.INLINE));
        when(plugin.flight()).thenReturn(flights);
        var replies = new java.util.concurrent.LinkedBlockingQueue<Runnable>();
        doAnswer(call -> { replies.add(call.getArgument(0, Runnable.class)); return null; }).when(plugin).onMain(any());
        commands.onCommand(console, root, "flycredit", new String[]{"info", "Alex"});
        var ready = replies.poll(3, TimeUnit.SECONDS);
        assertNotNull(ready);
        when(console.hasPermission("flycredit.admin")).thenReturn(false);
        ready.run();
        verify(plugin).message(console, "command.permission");
        verify(console, never()).sendMessage(any(net.kyori.adventure.text.Component.class));
    }

    @Test void aReconnectWithDifferentPermissionsCannotReceiveThePreviousAdminPanel() throws Exception {
        var viewer = mock(Player.class);
        var reconnected = mock(Player.class);
        UUID viewerId = UUID.randomUUID();
        when(viewer.getUniqueId()).thenReturn(viewerId);
        when(viewer.hasPermission("flycredit.admin")).thenReturn(true);
        when(plugin.getServer().getPlayer(viewerId)).thenReturn(reconnected);
        var flights = mock(FlightService.class, withSettings().mockMaker(MockMakers.INLINE));
        when(plugin.flight()).thenReturn(flights);
        var replies = new java.util.concurrent.LinkedBlockingQueue<Runnable>();
        doAnswer(call -> { replies.add(call.getArgument(0, Runnable.class)); return null; }).when(plugin).onMain(any());
        commands.onCommand(viewer, root, "flycredit", new String[]{"info", "Alex"});
        var ready = replies.poll(3, TimeUnit.SECONDS);
        assertNotNull(ready); ready.run();
        verify(plugin).message(reconnected, "command.permission");
        verify(viewer, never()).sendMessage(any(net.kyori.adventure.text.Component.class));
        verify(reconnected, never()).sendMessage(any(net.kyori.adventure.text.Component.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"info", "add"})
    void delayedAccountLookupErrorsRespectTheViewersCurrentAccess(String action) throws Exception {
        var flights = mock(FlightService.class, withSettings().mockMaker(MockMakers.INLINE));
        when(plugin.flight()).thenReturn(flights);
        var replies = new java.util.concurrent.LinkedBlockingQueue<Runnable>();
        doAnswer(call -> { replies.add(call.getArgument(0, Runnable.class)); return null; }).when(plugin).onMain(any());
        String[] args = action.equals("add") ? new String[]{"add", "Unknown", "1"} : new String[]{"info", "Unknown"};
        commands.onCommand(console, root, "flycredit", args);
        var ready = replies.poll(3, TimeUnit.SECONDS);
        assertNotNull(ready);
        when(console.hasPermission("flycredit.admin")).thenReturn(false);
        ready.run();
        verify(plugin).message(console, "command.permission");
        verify(plugin, never()).report(eq(console), any());
    }

    @Test void anAdminLosingAccessWhileResolvingTheDisplayNameReceivesNoAccountDetails() throws Exception {
        var flights = mock(FlightService.class, withSettings().mockMaker(MockMakers.INLINE));
        when(plugin.flight()).thenReturn(flights);
        var replies = new java.util.concurrent.LinkedBlockingQueue<Runnable>();
        doAnswer(call -> { replies.add(call.getArgument(0, Runnable.class)); return null; }).when(plugin).onMain(any());
        when(player.getName()).thenAnswer(call -> {
            doReturn(false).when(console).hasPermission("flycredit.admin");
            return "Alex";
        });
        commands.onCommand(console, root, "flycredit", new String[]{"info", "Alex"});
        var reply = replies.poll(3, TimeUnit.SECONDS);
        assertNotNull(reply); reply.run();
        verify(console, never()).sendMessage(any(net.kyori.adventure.text.Component.class));
        verify(plugin).message(console, "command.permission");
    }

    @ParameterizedTest
    @ValueSource(strings = {"info","add","oldReadFailure"})
    void aDelayedReplyCannotDisplayOrReportThePreviousDatabasesResult(String action) throws Exception {
        var replies = new java.util.concurrent.LinkedBlockingQueue<Runnable>();
        doAnswer(call -> { replies.add(call.getArgument(0, Runnable.class)); return null; }).when(plugin).onMain(any());
        when(plugin.flight()).thenReturn(mock(FlightService.class, withSettings().mockMaker(MockMakers.INLINE)));
        when(plugin.getLogger()).thenReturn(java.util.logging.Logger.getAnonymousLogger());
        if (action.equals("oldReadFailure")) {
            var failing = mock(DatabaseWorker.class, withSettings().mockMaker(MockMakers.INLINE));
            doReturn(java.util.concurrent.CompletableFuture.failedFuture(new java.sql.SQLException("old reader")))
                    .when(failing).submit(any());
            doReturn(failing).when(plugin).database();
        }
        String[] args = action.equals("add") ? new String[]{"add", "Alex", "1"} : new String[]{"info", "Alex"};
        commands.onCommand(console, root, "flycredit", args);
        var delayed = replies.poll(3, TimeUnit.SECONDS);
        assertNotNull(delayed);
        doReturn(mock(DatabaseWorker.class, withSettings().mockMaker(MockMakers.INLINE))).when(plugin).database();
        delayed.run();
        verify(console, never()).sendMessage(any(net.kyori.adventure.text.Component.class));
        verify(plugin, never()).message(any(), anyString(), any(Object[].class));
        verify(plugin, never()).report(any(), any());
        verify(plugin, never()).failClosed(any());
        assertEquals(action.equals("add") ? 360_000 : 300_000, database.critical(s -> s.account(id).available()).join());
    }

    @ParameterizedTest
    @ValueSource(strings = {"add", "flycreditadd", "info", "flycreditinfo"})
    void aConflictingOfflineCacheEntryCannotSelectAnAccountByName(String action) throws Exception {
        UUID cachedId = UUID.randomUUID();
        var cached = mock(org.bukkit.OfflinePlayer.class);
        when(cached.getUniqueId()).thenReturn(cachedId);
        when(plugin.getServer().getOfflinePlayerIfCached("OldName")).thenReturn(cached);
        database.critical(s -> { s.observe(id, "oldname", null); return null; }).join();
        when(plugin.flight()).thenReturn(mock(FlightService.class, withSettings().mockMaker(MockMakers.INLINE)));
        boolean add = action.endsWith("add");
        var alias = mock(Command.class);
        when(alias.getName()).thenReturn(action);
        boolean compat = action.startsWith("flycredit");
        String[] args = compat ? (add ? new String[]{"OldName","1"} : new String[]{"OldName"})
                : (add ? new String[]{"add","OldName","1"} : new String[]{"info","OldName"});
        commands.onCommand(console, compat ? alias : root, compat ? action : "flycredit", args);
        var error = org.mockito.ArgumentCaptor.forClass(Throwable.class);
        verify(plugin, timeout(3000)).report(eq(console), error.capture());
        assertEquals("account.ambiguous", assertInstanceOf(it.flycredit.core.CreditException.class,
                FlyCreditPlugin.causeOf(error.getValue())).key());
        assertEquals(300_000, database.critical(s -> s.account(id).available()).join());
        assertEquals(0, database.critical(s -> s.account(cachedId).available()).join());
        verify(console, never()).sendMessage(any(net.kyori.adventure.text.Component.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"cacheOnly","agree","online","uuid"})
    void anUnambiguousCachedNameOrAnExplicitIdentityKeepsWorking(String source) throws Exception {
        var other = UUID.randomUUID();
        var cached = mock(org.bukkit.OfflinePlayer.class);
        when(cached.getUniqueId()).thenReturn(id);
        String argument = source.equals("uuid") ? id.toString() : "AccountName";
        when(plugin.getServer().getOfflinePlayerIfCached("AccountName")).thenReturn(cached);
        if (source.equals("agree")) database.critical(s -> { s.observe(id, "accountname", null); return null; }).join();
        if (source.equals("online") || source.equals("uuid")) {
            database.critical(s -> { s.observe(other, "AccountName", null); return null; }).join();
            if (source.equals("online")) when(plugin.getServer().getPlayerExact("AccountName")).thenReturn(player);
        }
        commands.onCommand(console, root, "flycredit", new String[]{"add", argument, "1"});
        assertEquals(360_000, database.critical(s -> s.account(id).available()).join());
        assertEquals(0, database.critical(s -> s.account(other).available()).join());
        verify(plugin, never()).report(any(),any());
    }
}
