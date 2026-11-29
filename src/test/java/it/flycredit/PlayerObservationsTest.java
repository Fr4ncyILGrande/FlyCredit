package it.flycredit;

import it.flycredit.integration.PlayTimeHook;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockMakers;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PlayerObservationsTest {
    @TempDir Path directory;

    @Test void departedPlayersCannotDelayTheNextOnlinePlayersFirstSnapshot() throws Exception {
        var database = new DatabaseWorker();
        database.open(directory.resolve("departures.db"));
        try {
            var plugin = mock(FlyCreditPlugin.class, withSettings().mockMaker(MockMakers.INLINE));
            var ptm = mock(PlayTimeHook.class, withSettings().mockMaker(MockMakers.INLINE));
            var server = mock(Server.class);
            when(plugin.database()).thenReturn(database); when(plugin.playtime()).thenReturn(ptm);
            when(plugin.getServer()).thenReturn(server);
            var observations = new PlayerObservations(plugin);
            var disconnected = mock(Player.class);
            for (int i = 1; i <= 100; i++) {
                when(disconnected.getUniqueId()).thenReturn(new UUID(0, i));
                observations.add(disconnected); observations.remove(disconnected);
            }
            var joined = mock(Player.class);
            UUID id = new UUID(1, 100);
            when(joined.getUniqueId()).thenReturn(id); when(joined.getName()).thenReturn("Joined");
            when(server.getPlayer(id)).thenReturn(joined);
            doReturn(List.of(joined)).when(server).getOnlinePlayers(); when(ptm.playtimeTicks(joined)).thenReturn(7L);
            observations.tick();
            assertEquals(7L, database.critical(s -> s.account(id).playtimeTicks()).join());
            verify(server, times(2)).getPlayer(id);
            verify(ptm, never()).playtimeTicks(disconnected);
        } finally { database.close(); }
    }

    @Test void aJoinDuringPlaytimeSamplingKeepsTheCurrentAndNewBatch() throws Exception {
        var plugin = mock(FlyCreditPlugin.class, withSettings().mockMaker(MockMakers.INLINE));
        var ptm = mock(PlayTimeHook.class, withSettings().mockMaker(MockMakers.INLINE));
        var server = mock(Server.class);
        var observations = new PlayerObservations(plugin);
        var all = new java.util.ArrayList<Player>();
        for (int i = 0; i < 3; i++) {
            UUID id = new UUID(0, i + 1);
            Player p = mock(Player.class);
            when(p.getUniqueId()).thenReturn(id); when(p.getName()).thenReturn("Player" + i);
            when(server.getPlayer(id)).thenReturn(p);
            all.add(p);
        }
        doReturn(all.subList(0, 2)).when(server).getOnlinePlayers();
        when(plugin.getServer()).thenReturn(server); when(plugin.playtime()).thenReturn(ptm);
        when(ptm.playtimeTicks(any())).thenReturn(18L);
        when(ptm.playtimeTicks(all.getFirst())).thenAnswer(call -> { observations.add(all.getLast()); return 10L; });
        var db = new DatabaseWorker();
        db.open(directory.resolve("joins.db"));
        try {
            when(plugin.database()).thenReturn(db);
            observations.tick(); db.critical(s -> null).join();
            observations.tick(); db.critical(s -> null).join();
            for (var p : all) {
                assertEquals(p == all.getFirst() ? 10L : 18L, db.critical(s -> s.account(p.getUniqueId()).playtimeTicks()).join());
                verify(ptm).playtimeTicks(p);
            }
        } finally { db.close(); }
    }

    @Test void aLogoutFromTheOldConnectionCannotRemoveAReconnectedPlayersSnapshot() throws Exception {
        var plugin = mock(FlyCreditPlugin.class, withSettings().mockMaker(MockMakers.INLINE));
        var ptm = mock(PlayTimeHook.class, withSettings().mockMaker(MockMakers.INLINE));
        var server = mock(Server.class);
        var queue = new PlayerObservations(plugin);
        UUID id = UUID.randomUUID();
        var old = mock(Player.class); var current = mock(Player.class);
        when(old.getUniqueId()).thenReturn(id); when(current.getUniqueId()).thenReturn(id);
        when(current.getName()).thenReturn("Current"); when(server.getPlayer(id)).thenReturn(current);
        when(plugin.getServer()).thenReturn(server); when(plugin.playtime()).thenReturn(ptm);
        when(ptm.playtimeTicks(current)).thenReturn(55L);
        var db = new DatabaseWorker();
        db.open(directory.resolve("rejoined.db"));
        try {
            when(plugin.database()).thenReturn(db);
            queue.tick(); queue.add(old); queue.add(current); queue.remove(old);
            queue.tick();
            assertEquals(55L, db.critical(s -> s.account(id).playtimeTicks()).join());
            verify(ptm, never()).playtimeTicks(old);
        } finally { db.close(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void aSamplerRetiredInsidePlayTimeManagerCannotWriteIntoTheNextDatabase(boolean reenabled) throws Exception {
        var plugin = mock(FlyCreditPlugin.class, withSettings().mockMaker(MockMakers.INLINE));
        var ptm = mock(PlayTimeHook.class, withSettings().mockMaker(MockMakers.INLINE));
        var server = mock(Server.class);
        var first = mock(Player.class); var second = mock(Player.class);
        var firstId = UUID.randomUUID(); var secondId = UUID.randomUUID();
        when(first.getUniqueId()).thenReturn(firstId); when(second.getUniqueId()).thenReturn(secondId);
        when(first.getName()).thenReturn("First"); when(second.getName()).thenReturn("Second");
        when(server.getPlayer(firstId)).thenReturn(first); when(server.getPlayer(secondId)).thenReturn(second);
        doReturn(List.of(first, second)).when(server).getOnlinePlayers();
        when(plugin.getServer()).thenReturn(server); when(plugin.playtime()).thenReturn(ptm);
        var old = new DatabaseWorker(); var current = new DatabaseWorker();
        try {
            old.open(directory.resolve("old.db")); current.open(directory.resolve("current.db"));
            when(plugin.database()).thenReturn(old);
            when(ptm.playtimeTicks(first)).thenAnswer(call -> {
                when(plugin.database()).thenReturn(reenabled ? current : null); return 12L;
            });
            new PlayerObservations(plugin).tick();
            assertNull(current.critical(s -> s.account(firstId).name()).join());
            assertNull(old.critical(s -> s.account(firstId).name()).join());
            verify(ptm, never()).playtimeTicks(second);
        } finally { old.close(); current.close(); }
    }

    @Test void capacityTakenDuringSamplingRetriesTheFreshObservation() throws Exception {
        var plugin = mock(FlyCreditPlugin.class, withSettings().mockMaker(MockMakers.INLINE));
        var ptm = mock(PlayTimeHook.class, withSettings().mockMaker(MockMakers.INLINE));
        var server = mock(Server.class);
        var queue = new PlayerObservations(plugin);
        var db = new DatabaseWorker(1, 4);
        var gate = new CountDownLatch(1);
        var player = mock(Player.class); UUID id = UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(id); when(player.getName()).thenReturn("Joined");
        when(plugin.getServer()).thenReturn(server); when(plugin.playtime()).thenReturn(ptm);
        when(server.getPlayer(id)).thenReturn(player); when(plugin.database()).thenReturn(db);
        doAnswer(call -> { call.getArgument(0, Runnable.class).run(); return null; }).when(plugin).onMain(any());
        when(ptm.playtimeTicks(player)).thenAnswer(call -> {
            db.submit(s -> { gate.await(3, TimeUnit.SECONDS); return null; }); return 17L;
        }).thenReturn(23L);
        db.open(directory.resolve("busy.db"));
        try {
            queue.add(player); queue.tick(); gate.countDown(); db.critical(s -> null).join();
            queue.tick();
            assertEquals(23L, db.critical(s -> s.account(id).playtimeTicks()).join());
            verify(plugin, never()).report(any(), any());
        } finally { gate.countDown(); db.close(); }
    }

    @Test void spreadsJoinBurstsOverTimeAndRetriesWhenStorageIsBusy() throws Exception {
        var database = new DatabaseWorker(1, 8);
        database.open(directory.resolve("observations.db"));
        var gate = new CountDownLatch(1);
        try {
            var plugin = mock(FlyCreditPlugin.class, withSettings().mockMaker(MockMakers.INLINE));
            var ptm = mock(PlayTimeHook.class, withSettings().mockMaker(MockMakers.INLINE));
            var server = mock(Server.class);
            when(plugin.database()).thenReturn(database);
            when(plugin.playtime()).thenReturn(ptm);
            when(plugin.getServer()).thenReturn(server);
            doAnswer(call -> { call.getArgument(0, Runnable.class).run(); return null; }).when(plugin).onMain(any());
            when(ptm.playtimeTicks(any())).thenReturn(1234L);
            var players = new LinkedHashMap<UUID, Player>();
            var observations = new PlayerObservations(plugin);
            for (int i = 1; i <= 100; i++) {
                UUID id = new UUID(0, i);
                Player p = mock(Player.class);
                when(p.getUniqueId()).thenReturn(id); when(p.getName()).thenReturn("Player" + i);
                players.put(id, p);
                observations.add(p); observations.add(p);
            }
            when(server.getPlayer(any(UUID.class))).thenAnswer(call -> players.get(call.getArgument(0)));
            doReturn(List.copyOf(players.values())).when(server).getOnlinePlayers();
            var busy = database.submit(s -> { gate.await(); return null; });
            observations.tick();
            verify(ptm, never()).playtimeTicks(any());
            gate.countDown(); busy.join();
            for (int i = 0; i < 4; i++) {
                observations.tick();
                database.critical(s -> null).get(3, TimeUnit.SECONDS);
            }
            verify(ptm, times(100)).playtimeTicks(any());
            for (var id : players.keySet())
                assertEquals(1234L, database.submit(s -> s.account(id).playtimeTicks()).join());
            verify(plugin, never()).report(any(), any());
        } finally { gate.countDown(); database.close(); }
    }

    @Test void aLogoutDuringThePlaytimeReadPreservesTheLastConfirmedProfile() throws Exception {
        var db = new DatabaseWorker(); db.open(directory.resolve("logout.db"));
        try {
            var plugin = mock(FlyCreditPlugin.class, withSettings().mockMaker(MockMakers.INLINE));
            var ptm = mock(PlayTimeHook.class, withSettings().mockMaker(MockMakers.INLINE));
            var server = mock(Server.class); var p = mock(Player.class); UUID id = UUID.randomUUID();
            when(plugin.database()).thenReturn(db); when(plugin.playtime()).thenReturn(ptm); when(plugin.getServer()).thenReturn(server);
            doReturn(List.of(p)).when(server).getOnlinePlayers(); when(server.getPlayer(id)).thenReturn(p);
            when(p.getUniqueId()).thenReturn(id); when(p.getName()).thenReturn("Departing");
            var queue = new PlayerObservations(plugin);
            when(ptm.playtimeTicks(p)).thenAnswer(call -> { queue.remove(p); doReturn(null).when(server).getPlayer(id); return 0L; });
            db.submit(store -> { store.observe(id, "Confirmed", 700L); return null; }).join();
            queue.tick();
            var account = db.critical(store -> store.account(id)).join();
            assertEquals("Confirmed", account.name()); assertEquals(700L, account.playtimeTicks());
        } finally { db.close(); }
    }
}
