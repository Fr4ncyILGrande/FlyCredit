package it.flycredit;

import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.bukkit.Server;
import org.bukkit.command.PluginCommand;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitScheduler;
import net.luckperms.api.LuckPerms;
import net.luckperms.api.LuckPermsProvider;
import com.griefdefender.api.GriefDefender;
import com.griefdefender.api.Registry;
import com.griefdefender.api.claim.TrustType;
import it.flycredit.integration.ClaimAccess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockMakers;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Objects;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;

class DependencyStartupTest {
    private PluginManager enabledDependencies() {
        PluginManager manager = mock(PluginManager.class);
        for (String name : new String[]{"GriefDefender", "LuckPerms", "PlayTimeManager"}) {
            Plugin dependency = mock(Plugin.class);
            when(dependency.isEnabled()).thenReturn(true);
            when(manager.getPlugin(name)).thenReturn(dependency);
        }
        return manager;
    }

    @Test void aBrokenChatSenderCannotSuppressTheOriginalStorageFailure() {
        var plugin = mock(FlyCreditPlugin.class, withSettings().mockMaker(MockMakers.INLINE));
        var player = mock(Player.class);
        var disk = new java.sql.SQLException("disk unavailable");
        var chat = new IllegalStateException("connection closed");
        doCallRealMethod().when(plugin).report(any(), any());
        doThrow(chat).when(plugin).message(player, "error.unexpected");
        plugin.report(player, new java.util.concurrent.CompletionException(disk));
        verify(plugin).failClosed(disk);
        assertEquals(List.of(chat), List.of(disk.getSuppressed()));
    }

    @Test void allowsStartupWhenAllDependenciesAreEnabled() {
        assertDoesNotThrow(() -> FlyCreditPlugin.requireDependencies(enabledDependencies()));
    }

    @ParameterizedTest
    @CsvSource({"false, false", "true, false", "false, true", "true, true"})
    void guestFlightAndGiftRecipientsAreIndependentAtStartup(boolean customRanks, boolean allowGuests,
                                                               @TempDir Path directory) throws Exception {
        YamlConfiguration config;
        try (var input = new InputStreamReader(Objects.requireNonNull(getClass().getResourceAsStream("/config.yml")), StandardCharsets.UTF_8)) {
            config = YamlConfiguration.loadConfiguration(input);
        }
        Set<String> expected = Set.copyOf(config.getStringList("transfer.allowed-recipient-groups"));
        assertTrue(expected.isEmpty());
        assertTrue(config.isList(ClaimAccess.TRUST_SETTING));
        assertTrue(config.getList(ClaimAccess.TRUST_SETTING).isEmpty());
        if (allowGuests) config.set(ClaimAccess.TRUST_SETTING, List.of("container"));
        if (customRanks) {
            config.set("transfer.allowed-recipient-groups", List.of(" Explorer ", " ", "explorer"));
            expected = Set.of("explorer");
        }
        java.nio.file.Files.writeString(directory.resolve("config.yml"), config.saveToString());
        var plugin = mock(FlyCreditPlugin.class, withSettings().mockMaker(MockMakers.INLINE));
        var server = mock(Server.class);
        var manager = enabledDependencies();
        var command = mock(PluginCommand.class, withSettings().mockMaker(MockMakers.INLINE));
        when(server.getPluginManager()).thenReturn(manager);
        var scheduler = mock(BukkitScheduler.class);
        when(server.getScheduler()).thenReturn(scheduler);
        when(plugin.getServer()).thenReturn(server);
        when(plugin.getConfig()).thenReturn(config);
        when(plugin.getDataFolder()).thenReturn(directory.toFile());
        when(plugin.getCommand(anyString())).thenReturn(command);
        when(plugin.getLogger()).thenReturn(Logger.getAnonymousLogger());
        when(plugin.playtime()).thenCallRealMethod();
        when(plugin.flight()).thenCallRealMethod();
        when(plugin.claimAccess()).thenCallRealMethod();
        when(plugin.database()).thenCallRealMethod();
        when(plugin.isEnabled()).thenReturn(true);
        doCallRealMethod().when(plugin).onMain(any(Runnable.class));
        doCallRealMethod().when(plugin).onEnable();
        doCallRealMethod().when(plugin).onDisable();
        var luckPerms = mock(LuckPerms.class);
        var registry = mock(Registry.class);
        var container = mock(TrustType.class);
        when(container.getId()).thenReturn("griefdefender:container");
        when(registry.getAllOf(TrustType.class)).thenReturn(List.of(container));
        try (var provider = mockStatic(LuckPermsProvider.class, withSettings().mockMaker(MockMakers.INLINE));
             var gd = mockStatic(GriefDefender.class, withSettings().mockMaker(MockMakers.INLINE))) {
            gd.when(GriefDefender::getRegistry).thenReturn(registry);
            provider.when(LuckPermsProvider::get).thenReturn(luckPerms);
            plugin.onEnable();
            verify(manager, never()).disablePlugin(plugin);
            assertNotNull(plugin.flight());
            verify(manager).registerEvents(plugin.flight(), plugin);
            assertEquals(expected, plugin.playtime().recipientGroups());
            assertEquals(allowGuests ? List.of("container") : List.of(), plugin.claimAccess().guestTypeIds());
            if (plugin.playtime().recipientGroups().isEmpty()) {
                assertFalse(plugin.playtime().canReceive(mock(Player.class)));
                verifyNoInteractions(luckPerms);
            }
            var posted = new java.util.ArrayList<Runnable>();
            doAnswer(call -> { posted.add(call.getArgument(1, Runnable.class)); return null; })
                    .when(scheduler).runTask(eq(plugin), any(Runnable.class));
            var delivered = new java.util.concurrent.atomic.AtomicInteger();
            var id = java.util.UUID.randomUUID();
            plugin.database().submit(s -> s.addCredit(id, 3_000, "console")).join();
            plugin.onMain(() -> delivered.addAndGet(100));
            var clocks = org.mockito.ArgumentCaptor.forClass(Runnable.class);
            verify(scheduler, times(2)).runTaskTimer(eq(plugin), clocks.capture(), anyLong(), anyLong());
            var oldTimers = clocks.getAllValues();
            plugin.onDisable();
            oldTimers.forEach(Runnable::run);
            verify(plugin, never()).failClosed(any());
            plugin.onEnable();
            clearInvocations(server);
            oldTimers.forEach(Runnable::run);
            verify(server, never()).getOnlinePlayers();
            plugin.onMain(delivered::incrementAndGet);
            assertEquals(2, posted.size());
            posted.forEach(Runnable::run);
            assertEquals(1, delivered.get());
            assertEquals(3_000, plugin.database().submit(s -> s.account(id)).join().available());
            // Restoring Bukkit abilities can invoke a plugin that disables FlyCredit during startup.
            plugin.onDisable();
            clearInvocations(scheduler, manager);
            var initial = mock(Player.class); var other = mock(Player.class);
            when(initial.isOnline()).thenReturn(true);
            var roster = new java.util.ArrayList<>(List.of(initial, other));
            var data = mock(org.bukkit.persistence.PersistentDataContainer.class);
            doReturn(roster).when(server).getOnlinePlayers();
            var first = new java.util.concurrent.atomic.AtomicBoolean(true);
            when(initial.getPersistentDataContainer()).thenAnswer(call -> {
                if (first.getAndSet(false)) { roster.remove(other); plugin.onDisable(); }
                return data;
            });
            plugin.onEnable();
            assertNull(plugin.database());
            verify(scheduler, never()).runTaskTimer(eq(plugin), any(Runnable.class), anyLong(), anyLong());
            verify(manager, never()).disablePlugin(plugin);
            verify(other, never()).getPersistentDataContainer();
        } finally {
            plugin.onDisable();
        }
    }

    @Test void aBusyDatabaseCanRecoverBeforeQueuedCommandsWithoutHoldingTheServerThread(@TempDir Path directory) throws Exception {
        var path = directory.resolve("flycredit.db");
        var id = java.util.UUID.randomUUID();
        var token = java.util.UUID.randomUUID();
        try (var old = new it.flycredit.core.CreditStore(path)) {
            old.addCredit(id, 9_000, "console");
            old.reserve(id, token, 4_000);
            old.checkpoint(id, token, 2_500, false);
        }
        var config = new YamlConfiguration();
        config.set(ClaimAccess.TRUST_SETTING, List.of());
        java.nio.file.Files.writeString(directory.resolve("config.yml"), config.saveToString());
        var plugin = mock(FlyCreditPlugin.class, withSettings().mockMaker(MockMakers.INLINE));
        var server = mock(Server.class);
        var manager = enabledDependencies();
        when(server.getPluginManager()).thenReturn(manager);
        when(server.getScheduler()).thenReturn(mock(BukkitScheduler.class));
        when(plugin.getServer()).thenReturn(server);
        when(plugin.getConfig()).thenReturn(config);
        when(plugin.getDataFolder()).thenReturn(directory.toFile());
        when(plugin.getCommand(anyString())).thenReturn(mock(PluginCommand.class, withSettings().mockMaker(MockMakers.INLINE)));
        when(plugin.getLogger()).thenReturn(Logger.getAnonymousLogger());
        when(plugin.database()).thenCallRealMethod();
        doCallRealMethod().when(plugin).onEnable();
        doCallRealMethod().when(plugin).onDisable();

        try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite:" + path);
             var st = db.createStatement();
             var provider = mockStatic(LuckPermsProvider.class, withSettings().mockMaker(MockMakers.INLINE))) {
            provider.when(LuckPermsProvider::get).thenReturn(mock(LuckPerms.class));
            st.execute("BEGIN IMMEDIATE");
            plugin.onEnable();
            verify(manager, never()).disablePlugin(plugin);
            var firstRead = plugin.database().submit(store -> store.account(id));
            assertFalse(firstRead.isDone());
            st.execute("COMMIT");
            var account = firstRead.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(7_500, account.available());
            assertEquals(0, account.reserved());
            assertEquals(1_500, account.used());
        } finally {
            plugin.onDisable();
        }
    }

    @Test void malformedConfigStopsStartupBeforeOpeningTheDatabase(@TempDir Path directory) throws Exception {
        var file = directory.resolve("config.yml");
        String broken = "flight: [unfinished";
        java.nio.file.Files.writeString(file, broken);
        var plugin = mock(FlyCreditPlugin.class, withSettings().mockMaker(MockMakers.INLINE));
        var server = mock(Server.class);
        var manager = enabledDependencies();
        when(plugin.getServer()).thenReturn(server);
        when(server.getPluginManager()).thenReturn(manager);
        when(plugin.getDataFolder()).thenReturn(directory.toFile());
        when(plugin.getLogger()).thenReturn(Logger.getAnonymousLogger());
        doCallRealMethod().when(plugin).onEnable();
        plugin.onEnable();
        verify(manager).disablePlugin(plugin);
        assertEquals(broken, java.nio.file.Files.readString(file));
        assertFalse(java.nio.file.Files.exists(directory.resolve("flycredit.db")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"GriefDefender", "LuckPerms", "PlayTimeManager"})
    void rejectsAPluginThatWasFoundButFailedToEnable(String name) {
        PluginManager manager = enabledDependencies();
        when(manager.getPlugin(name).isEnabled()).thenReturn(false);
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> FlyCreditPlugin.requireDependencies(manager));
        assertTrue(error.getMessage().contains(name + " is disabled"));
        assertTrue(error.getMessage().contains("cannot start the database or enable flight"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"GriefDefender", "LuckPerms", "PlayTimeManager"})
    void rejectsAMissingDependencyWithItsName(String name) {
        PluginManager manager = enabledDependencies();
        when(manager.getPlugin(name)).thenReturn(null);
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> FlyCreditPlugin.requireDependencies(manager));
        assertTrue(error.getMessage().contains(name + " is missing"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"disable", "restart", "retiredError"})
    void stoppingDuringProviderStartupCannotReopenStorageOrDisableTheNextGeneration(
            String action, @TempDir Path directory) throws Exception {
        var plugin = mock(FlyCreditPlugin.class, withSettings().mockMaker(MockMakers.INLINE));
        var server = mock(Server.class); var manager = enabledDependencies(); var scheduler = mock(BukkitScheduler.class);
        var config = new YamlConfiguration(); config.set(ClaimAccess.TRUST_SETTING, List.of());
        java.nio.file.Files.writeString(directory.resolve("config.yml"), config.saveToString());
        when(plugin.getServer()).thenReturn(server); when(plugin.getDataFolder()).thenReturn(directory.toFile());
        when(plugin.getConfig()).thenReturn(config); when(plugin.getLogger()).thenReturn(Logger.getAnonymousLogger());
        when(server.getPluginManager()).thenReturn(manager); when(server.getScheduler()).thenReturn(scheduler);
        when(plugin.getCommand(anyString())).thenReturn(mock(PluginCommand.class, withSettings().mockMaker(MockMakers.INLINE)));
        when(plugin.database()).thenCallRealMethod(); when(plugin.flight()).thenCallRealMethod();
        when(plugin.playtime()).thenCallRealMethod(); when(plugin.isEnabled()).thenReturn(true);
        doCallRealMethod().when(plugin).onEnable(); doCallRealMethod().when(plugin).onDisable();
        var first = new java.util.concurrent.atomic.AtomicBoolean(true);
        var nextWriter = new java.util.concurrent.atomic.AtomicReference<DatabaseWorker>();
        var lp = mock(LuckPerms.class);
        try (var provider = mockStatic(LuckPermsProvider.class, withSettings().mockMaker(MockMakers.INLINE))) {
            provider.when(LuckPermsProvider::get).thenAnswer(call -> {
                if (first.getAndSet(false)) {
                    plugin.onDisable();
                    if (!action.equals("disable")) {
                        plugin.onEnable();
                        nextWriter.set(plugin.database());
                        if (action.equals("retiredError")) throw new IllegalStateException("Retired provider");
                    }
                }
                return lp;
            });
            plugin.onEnable();
            if (action.equals("disable")) {
                assertNull(plugin.database()); assertNull(plugin.flight()); assertNull(plugin.playtime());
                assertFalse(java.nio.file.Files.exists(directory.resolve("flycredit.db")));
                verifyNoInteractions(scheduler);
            } else {
                assertNotNull(nextWriter.get()); assertSame(nextWriter.get(), plugin.database());
                verify(scheduler, times(2)).runTaskTimer(eq(plugin), any(Runnable.class), anyLong(), anyLong());
                assertEquals(6_000, plugin.database().submit(s -> s.addCredit(new java.util.UUID(7, 1), 6_000, "console")).join().available());
            }
            verify(manager, never()).disablePlugin(plugin);
        } finally {
            var current = plugin.database();
            plugin.onDisable();
            if (nextWriter.get() != null && nextWriter.get() != current) nextWriter.get().close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"active", "disabled", "disabledLinkage"})
    void aScheduledFailureBelongsToTheLifecycleThatStartedTheTask(String state) {
        var plugin = mock(FlyCreditPlugin.class, withSettings().mockMaker(MockMakers.INLINE));
        var server = mock(Server.class);
        var scheduler = mock(BukkitScheduler.class);
        when(plugin.getServer()).thenReturn(server); when(server.getScheduler()).thenReturn(scheduler);
        when(plugin.isEnabled()).thenReturn(true);
        doCallRealMethod().when(plugin).onDisable(); doCallRealMethod().when(plugin).onMain(any());
        var error = new IllegalStateException("provider stopped");
        plugin.onMain(() -> {
            if (!state.equals("active")) plugin.onDisable();
            if (state.equals("disabledLinkage")) throw new LinkageError("provider unloaded");
            throw error;
        });
        var posted = org.mockito.ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).runTask(eq(plugin), posted.capture());
        posted.getValue().run();
        if (state.equals("active")) verify(plugin).failClosed(error);
        else verify(plugin, never()).failClosed(any());
    }
}
