package it.flycredit;

import com.griefdefender.api.Core;
import com.griefdefender.api.GriefDefender;
import com.griefdefender.api.Registry;
import com.griefdefender.api.claim.Claim;
import com.griefdefender.api.claim.TrustType;
import it.flycredit.core.*;
import it.flycredit.integration.ClaimAccess;
import org.bukkit.*;
import org.bukkit.boss.BossBar;
import org.bukkit.boss.BarColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityPotionEffectEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerToggleFlightEvent;
import org.bukkit.util.BoundingBox;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockMakers;
import org.mockito.ArgumentCaptor;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Actual session code and SQLite writer; Bukkit players and the GD boundary are controlled doubles. */
class FlightServiceTest {
    @TempDir Path temp;
    DatabaseWorker database;
    FlightService flight;
    FlightService.Host host;
    BossBar bar = mock(BossBar.class);
    Player player;
    World world;
    UUID id = UUID.randomUUID();
    AtomicLong time = new AtomicLong();
    Queue<Runnable> main = new ConcurrentLinkedQueue<>();
    List<Throwable> failures = new ArrayList<>();
    boolean allowed = true, grounded, allowFlight, flying, online = true;
    final Map<NamespacedKey, Object> playerData = new HashMap<>();
    int slowTicks;
    final FallProtection.SlowFall slowFall = new FallProtection.SlowFall() {
        public boolean apply(Player p, int ticks) {
            if (slowTicks != 0) return false;
            slowTicks = ticks;
            return true;
        }
        public void remove(Player p, int maximumTicks) {
            if (slowTicks > 0 && slowTicks <= maximumTicks) slowTicks = 0;
        }
    };
    @BeforeEach void setup() throws Exception {
        database = new DatabaseWorker(); database.open(temp.resolve("test.db"));
        database.submit(s -> s.addCredit(id, 60_000, "test")).get(3, TimeUnit.SECONDS);
        player = mock(Player.class); world = mock(World.class);
        var data = mock(PersistentDataContainer.class);
        when(player.getPersistentDataContainer()).thenReturn(data);
        when(data.has(any(NamespacedKey.class))).thenAnswer(i -> playerData.containsKey(i.getArgument(0)));
        when(data.has(any(NamespacedKey.class), eq(PersistentDataType.BYTE)))
                .thenAnswer(i -> playerData.get(i.getArgument(0)) instanceof Byte);
        when(data.get(any(NamespacedKey.class), eq(PersistentDataType.BYTE)))
                .thenAnswer(i -> playerData.get(i.getArgument(0)));
        when(data.has(any(NamespacedKey.class), eq(PersistentDataType.INTEGER)))
                .thenAnswer(i -> playerData.get(i.getArgument(0)) instanceof Integer);
        when(data.getOrDefault(any(NamespacedKey.class), eq(PersistentDataType.INTEGER), anyInt()))
                .thenAnswer(i -> playerData.getOrDefault(i.getArgument(0), i.getArgument(2)));
        when(data.has(any(NamespacedKey.class), eq(PersistentDataType.LONG)))
                .thenAnswer(i -> playerData.get(i.getArgument(0)) instanceof Long);
        when(data.getOrDefault(any(NamespacedKey.class), eq(PersistentDataType.LONG), anyLong()))
                .thenAnswer(i -> playerData.getOrDefault(i.getArgument(0), i.getArgument(2)));
        when(data.get(any(NamespacedKey.class), eq(PersistentDataType.LONG)))
                .thenAnswer(i -> playerData.get(i.getArgument(0)));
        doAnswer(i -> { playerData.put(i.getArgument(0), i.getArgument(2)); return null; })
                .when(data).set(any(NamespacedKey.class), any(PersistentDataType.class), any());
        doAnswer(i -> { playerData.remove(i.getArgument(0)); return null; }).when(data).remove(any(NamespacedKey.class));
        when(player.getUniqueId()).thenReturn(id);
        when(player.getGameMode()).thenReturn(GameMode.SURVIVAL);
        when(player.getLocation()).thenReturn(new Location(world, 0, 70, 0));
        when(player.isOnline()).thenAnswer(i -> online);
        when(player.hasPermission("flycredit.use")).thenReturn(true);
        when(player.getAllowFlight()).thenAnswer(i -> allowFlight);
        when(player.isFlying()).thenAnswer(i -> flying);
        doAnswer(i -> { allowFlight = i.getArgument(0); return null; }).when(player).setAllowFlight(anyBoolean());
        doAnswer(i -> { flying = i.getArgument(0); return null; }).when(player).setFlying(anyBoolean());
        host = new FlightService.Host() {
            public DatabaseWorker database() { return database; }
            public void onMain(Runnable task) { main.add(task); }
            public <T> void persist(DatabaseWorker.Operation<T> op) {
                database.critical(op).whenComplete((r, e) -> { if (e != null) main.add(() -> failClosed(e)); });
            }
            public void message(CommandSender p, String key, Object... arguments) { Chat.notice(p, key, arguments); }
            public void report(CommandSender p, Throwable e) {
                if (!(e instanceof CreditException)) failClosed(e);
            }
            public void failClosed(Throwable e) { failures.add(e); flight.stopAll(false); }
            public BossBar createFlightBar() { return bar; }
            public Player onlinePlayer(UUID uuid) { return online && uuid.equals(id) ? player : null; }
            public void dependencyLost() { flight.stopAll(false); }
        };
        flight = new FlightService(host, (uuid, location) -> allowed, time::get, p -> grounded, 20, 15, false, slowFall);
    }
    @AfterEach void close() throws Exception {
        flight.stopAll(false); flush(); database.close();
    }
    void flush() throws Exception {
        for (int i = 0; i < 3; i++) {
            database.critical(s -> null).get(3, TimeUnit.SECONDS);
            Runnable task; while ((task = main.poll()) != null) task.run();
        }
    }
    CreditStore.Account account() throws Exception { return database.critical(s -> s.account(id)).get(3, TimeUnit.SECONDS); }
    void advance(long millis) { time.addAndGet(millis * 1_000_000L); flight.tick(); }
    private void deliverMove(PlayerMoveEvent event) {
        if (event instanceof org.bukkit.event.player.PlayerTeleportEvent teleport) flight.teleport(teleport);
        else flight.move(event);
        // Bukkit applies the final location after its last listener returns.
        Location actual = event.isCancelled() ? event.getFrom() : event.getTo();
        doReturn(actual).when(player).getLocation();
        Location rotated = actual.clone();
        rotated.setYaw(actual.getYaw() + 5);
        flight.move(new PlayerMoveEvent(player, actual, rotated));
    }

    @Test void aRestoredGrantIsRevokedOnceAndUnmarkedFlightIsLeftToItsOwner() throws Exception {
        flight.start(player, 10_000); flush();
        var playerSave = Map.copyOf(playerData);
        assertFalse(playerSave.isEmpty());
        advance(500);
        flight.stopManually(player); flush();
        playerData.putAll(playerSave);
        flying = allowFlight = true;
        flight.restorePlayer(player);
        assertFalse(flying); assertFalse(allowFlight);
        assertTrue(playerData.isEmpty());
        flying = allowFlight = true; // A flight grant owned by another plugin.
        flight.restorePlayer(player);
        assertTrue(flying); assertTrue(allowFlight);
        assertEquals(59_500, account().available());
        assertEquals(500, account().used());
    }

    @Test void flightBetweenTwoMovesInTheSameBlockIsChargedEvenBeforeTheNextTick() throws Exception {
        grounded = true;
        flight = new FlightService(host, (uuid, at) -> allowed, time::get, p -> grounded, 20, 15, true, slowFall);
        when(player.getWorld()).thenReturn(world);
        when(player.getX()).thenReturn(.5); when(player.getY()).thenReturn(64.0); when(player.getZ()).thenReturn(.5);
        when(player.getBoundingBox()).thenAnswer(call -> new BoundingBox(.2, 64, .2, .8, 65.8, .8));
        when(world.isChunkLoaded(0, 0)).thenReturn(true);
        var floor = new BoundingBox(0, 63, 0, 1, 64, 1);
        when(player.wouldCollideUsing(any())).thenAnswer(call -> floor.overlaps(call.getArgument(0, BoundingBox.class)));
        var surface = new Location(world, .5, 64, .5);
        var air = new Location(world, .5, 64.25, .5);
        flight.start(player, 10_000); flush();
        time.addAndGet(55_000_000);
        deliverMove(new PlayerMoveEvent(player, surface, air));
        verify(bar).setColor(BarColor.RED);
        time.addAndGet(325_000_000);
        assertEquals(9_675, flight.usageSnapshot(id).remaining());
        assertEquals(9_675, flight.remaining(id));
        deliverMove(new PlayerMoveEvent(player, air, surface));
        verify(bar, times(2)).setColor(BarColor.WHITE);
        time.addAndGet(400_000_000);
        flight.stopManually(player); flush();
        assertEquals(325, account().used()); assertEquals(59_675, account().available());
    }

    @Test void aRefundConfirmationWaitsForTheActualDatabaseCommit() throws Exception {
        flight.start(player, 10_000); flush(); advance(750); clearInvocations(player);
        var gate = new CountDownLatch(1);
        database.critical(s -> { gate.await(3, TimeUnit.SECONDS); return null; });
        try {
            flight.stopManually(player);
            assertFalse(allowFlight);
            verify(player, never()).sendMessage(any(net.kyori.adventure.text.Component.class));
            gate.countDown(); flush();
            assertTrue(ChatOutput.plain(ChatOutput.capture(player)).contains("Unused time returned"));
            assertEquals(59_250, account().available());
        } finally { gate.countDown(); }
    }

    @Test void largeYamlNumbersAreClampedBeforeNarrowingToAnInteger() {
        var yaml = new YamlConfiguration();
        yaml.set("value", 4_294_967_297L);
        assertEquals(200, FlightService.boundedSetting(yaml, "value", 20, 200));
        yaml.set("value", -4_294_967_295L);
        assertEquals(1, FlightService.boundedSetting(yaml, "value", 15, 60));
        yaml.set("value", java.math.BigInteger.TEN.pow(500));
        assertEquals(60, FlightService.boundedSetting(yaml, "value", 15, 60));
        yaml.set("value", Double.NaN);
        assertEquals(20, FlightService.boundedSetting(yaml, "value", 20, 200));
        yaml.set("value", "invalid");
        assertEquals(15, FlightService.boundedSetting(yaml, "value", 15, 60));
    }

    @Test void cleanupCanReceiveASynchronousPotionEventThatGrantsAnotherLanding() {
        var players = new LinkedHashMap<UUID, Player>();
        var all = new ArrayList<Player>();
        var owned = NamespacedKey.fromString("flycredit:fall_owns_effect");
        for (int i = 0; i < 3; i++) {
            Player p = mock(Player.class);
            UUID uid = new UUID(0, i + 1);
            var data = mock(PersistentDataContainer.class);
            when(data.has(owned)).thenReturn(true);
            when(data.has(owned, PersistentDataType.BYTE)).thenReturn(true);
            when(data.get(owned, PersistentDataType.BYTE)).thenReturn((byte) 1);
            when(p.getPersistentDataContainer()).thenReturn(data);
            when(p.getUniqueId()).thenReturn(uid);
            players.put(uid, p); all.add(p);
        }
        var effect = mock(FallProtection.SlowFall.class);
        var landings = new FallProtection(time::get, ignored -> false, players::get, 1, effect);
        doAnswer(call -> { landings.grantOnArrival(all.get(2)); return null; }).when(effect).remove(any(), anyInt());
        landings.grantOnArrival(all.get(0)); landings.grantOnArrival(all.get(1));
        landings.tick(time.addAndGet(2_000_000_000L));
        var impact = mock(EntityDamageEvent.class);
        when(impact.getEntity()).thenReturn(all.get(2));
        when(impact.getCause()).thenReturn(EntityDamageEvent.DamageCause.FALL);
        landings.fall(impact);
        verify(impact).setCancelled(true);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CREATIVE", "SPECTATOR"})
    void aNativeGameModeKeepsItsFlightAndOnlyThePluginsReservationIsSettled(String mode) throws Exception {
        var nativeMode = GameMode.valueOf(mode);
        flight.start(player, 5_000); flush(); advance(750);
        var playerSave = Map.copyOf(playerData);
        flight.gameMode(new PlayerGameModeChangeEvent(player, nativeMode, PlayerGameModeChangeEvent.Cause.COMMAND, null));
        when(player.getGameMode()).thenReturn(nativeMode);
        assertTrue(allowFlight); assertTrue(flying);
        playerData.putAll(playerSave); flight.restorePlayer(player);
        assertTrue(playerData.isEmpty());
        verify(player, never()).setAllowFlight(false);
        verify(player, never()).setFlying(false);
        flush(); assertEquals(750, account().used()); assertEquals(59_250, account().available());
    }

    @Test void teleportingFromTheGroundIntoTheAirProtectsTheActualArrival() throws Exception {
        grounded = true;
        flight.start(player, 10_000); flush();
        allowed = false;
        deliverMove(new org.bukkit.event.player.PlayerTeleportEvent(player, player.getLocation(), new Location(world, 4, 100, 0)));
        grounded = false; advance(50); flush();
        assertFalse(allowFlight); assertEquals(60_000, account().available());
        verify(impact(flight.landings())).setCancelled(true);
        verify(impact(flight.landings()), never()).setCancelled(true);
    }

    @Test void malformedSavedProtectionIsClearedWithoutChangingCreditOrDisablingFlight() throws Exception {
        playerData.put(NamespacedKey.fromString("flycredit:fall_remaining_ns"), "old value");
        flight.restorePlayer(player);
        assertTrue(playerData.isEmpty()); assertTrue(failures.isEmpty());
        assertEquals(60_000, account().available());
    }
    @Test void cancelledDeathKeepsFlyingAndARealDeathFollowedByRespawnSettlesOnlyOnce() throws Exception {
        var death = mock(PlayerDeathEvent.class);
        when(death.getEntity()).thenReturn(player);
        when(death.isCancelled()).thenReturn(true);
        var handler = FlightService.class.getMethod("death", PlayerDeathEvent.class).getAnnotation(EventHandler.class);
        var registered = new org.bukkit.plugin.RegisteredListener(flight,
                (listener, event) -> flight.death((PlayerDeathEvent) event), handler.priority(),
                mock(org.bukkit.plugin.Plugin.class), handler.ignoreCancelled());
        flight.start(player, 10_000); flush();
        advance(1_250);
        registered.callEvent(death);
        assertTrue(allowFlight); assertTrue(flight.active(id));
        advance(500);
        when(death.isCancelled()).thenReturn(false);
        registered.callEvent(death);
        var respawn = new org.bukkit.event.player.PlayerRespawnEvent(player, player.getLocation(), false, false, false,
                org.bukkit.event.player.PlayerRespawnEvent.RespawnReason.DEATH);
        flight.respawn(respawn);
        flush();
        assertFalse(allowFlight); assertFalse(flight.busy(id)); assertTrue(playerData.isEmpty());
        assertEquals(1_750, account().used()); assertEquals(58_250, account().available());
        verify(impact(flight.landings()), never()).setCancelled(true);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void losingPermissionInsideTheSameClaimReportsAccessLossDuringMovement(boolean activated) throws Exception {
        var server = mock(FlightService.Host.class, org.mockito.AdditionalAnswers.delegatesTo(host));
        flight = new FlightService(server, (uuid, at) -> true, time::get, p -> grounded, 20, 15, false, slowFall);
        flight.start(player, 3_000);
        if (activated) { flush(); time.set(500_000_000); }
        when(player.hasPermission("flycredit.use")).thenReturn(false);
        var move = new PlayerMoveEvent(player, new Location(world, 1, 70, 1), new Location(world, 2, 70, 1));
        deliverMove(move); flush();
        assertFalse(flight.busy(id));
        assertEquals(activated ? 500 : 0, account().used());
        verify(server).message(player, "flight.accessLost");
        verify(server, never()).message(player, "flight.leftClaim");
    }

    @Test void aWorldChangeRevalidatesItsDestinationAndDoesNotSettleTwice() throws Exception {
        flight.start(player, 20_000); flush(); advance(750);
        var changed = new org.bukkit.event.player.PlayerChangedWorldEvent(player, world);
        flight.world(changed);
        assertTrue(flight.active(id));
        allowed = false;
        flight.world(changed); flight.world(changed); flush();
        assertFalse(allowFlight); assertEquals(0, account().reserved());
        assertEquals(750, account().used()); assertEquals(59_250, account().available());
    }
    void toggleFlight(boolean enabled) throws ReflectiveOperationException {
        // Deliver the input to any subscribed handler before Bukkit applies the new ability flag.
        var event = new PlayerToggleFlightEvent(player, enabled);
        for (var method : FlightService.class.getMethods()) {
            if (method.isAnnotationPresent(EventHandler.class)
                    && Arrays.equals(method.getParameterTypes(), new Class<?>[]{PlayerToggleFlightEvent.class})) {
                method.invoke(flight, event);
            }
        }
        flying = enabled;
    }
    @ParameterizedTest
    @ValueSource(strings = {"it-IT", "en-US"})
    void infoUsesTheLiveMeterBeforeItsFirstSaveAndPauseStopsConsumption(String locale) throws Exception {
        when(player.locale()).thenReturn(Locale.forLanguageTag(locale));
        flight.start(player, 5_000);
        flush();
        var started = ChatOutput.capture(player);
        String label = locale.startsWith("it") ? "Volo avviato" : "Flight started";
        assertEquals("FlyCredit » " + label + " · 5s", ChatOutput.plain(started));
        assertEquals(net.kyori.adventure.text.format.NamedTextColor.GOLD, ChatOutput.part(started, "5s").color());
        advance(1_150);
        grounded = true;
        advance(50);
        advance(1_800);
        assertEquals(0, account().used());
        List<String> lines = ownInfoLines();
        assertEquals(3, lines.size());
        assertTrue(lines.get(1).endsWith("55s"));
        assertTrue(lines.get(2).endsWith("  ·  1s"));
        assertEquals(0, account().used());
    }
    @Test void guestFlightRequiresOptInAndRevocationSettlesTheLiveSession() throws Exception {
        var config = new YamlConfiguration();
        config.set(ClaimAccess.TRUST_SETTING, List.of());
        var logger = mock(Logger.class);
        var plugin = mock(FlyCreditPlugin.class, withSettings().mockMaker(MockMakers.INLINE));
        when(plugin.flight()).thenAnswer(call -> flight);
        var command = mock(Command.class);
        when(command.getName()).thenReturn("flycredit");
        var claim = mock(Claim.class);
        when(claim.getOwnerUniqueId()).thenReturn(UUID.randomUUID());
        var container = mock(TrustType.class);
        when(container.getId()).thenReturn("griefdefender:container");
        when(claim.getUserTrusts(container)).thenReturn(Set.of(id));
        var core = mock(Core.class);
        UUID worldId = UUID.randomUUID();
        when(world.getUID()).thenReturn(worldId);
        when(core.isEnabled(worldId)).thenReturn(true);
        when(core.getClaimAt(player.getLocation())).thenReturn(claim);
        var registry = mock(Registry.class);
        when(registry.getAllOf(TrustType.class)).thenReturn(List.of(container));
        try (var gd = mockStatic(GriefDefender.class, withSettings().mockMaker(MockMakers.INLINE))) {
            gd.when(GriefDefender::getCore).thenReturn(core);
            gd.when(GriefDefender::getRegistry).thenReturn(registry);
            var ownersOnly = ClaimAccess.fromConfig(config, logger);
            flight = new FlightService(host, ownersOnly::canFly, time::get, p -> grounded, 20, 15, false, slowFall);
            new FlyCreditCommands(plugin).onCommand(player, command, "flycredit", new String[]{"1"});
            flush();
            assertFalse(allowFlight);
            assertEquals(60_000, account().available());

            config.set(ClaimAccess.TRUST_SETTING, List.of("container"));
            var withGuests = ClaimAccess.fromConfig(config, logger);
            flight = new FlightService(host, withGuests::canFly, time::get, p -> grounded, 20, 15, false, slowFall);
            new FlyCreditCommands(plugin).onCommand(player, command, "flycredit", new String[]{"1"});
            flush();
            assertTrue(allowFlight);
            assertEquals(60_000, account().reserved());
            when(claim.getUserTrusts(container)).thenReturn(Set.of());
            for (int i = 0; i < 5; i++) advance(50);
            flush();
            assertFalse(allowFlight);
            assertEquals(0, account().reserved());
            assertEquals(250, account().used());
            assertEquals(59_750, account().available());
        }
    }
    @ParameterizedTest
    @ValueSource(strings = {"1.54", "1,54"})
    void flightCommandReservesExactlyTheChosenTimeAndOffRefundsTheRemainder(String amount) throws Exception {
        database.submit(s -> s.addCredit(id, 120_000, "test")).get(3, TimeUnit.SECONDS);
        var plugin = mock(FlyCreditPlugin.class, withSettings().mockMaker(MockMakers.INLINE));
        when(plugin.flight()).thenReturn(flight);
        var command = mock(Command.class);
        when(command.getName()).thenReturn("flycredit");
        var commands = new FlyCreditCommands(plugin);

        commands.onCommand(player, command, "flycredit", new String[]{amount});
        flush();
        assertTrue(allowFlight);
        assertEquals(114_000, flight.remaining(id));
        assertEquals(114_000, account().reserved());
        assertEquals(66_000, account().available());

        advance(54_000);
        commands.onCommand(player, command, "flycredit", new String[]{"off"});
        flush();
        assertFalse(allowFlight);
        assertEquals(0, account().reserved());
        assertEquals(54_000, account().used());
        assertEquals(126_000, account().available());
    }

    @Test void startingRequiresTheFullCommandNameAndAnExplicitDuration() throws Exception {
        var plugin = mock(FlyCreditPlugin.class, withSettings().mockMaker(MockMakers.INLINE));
        when(plugin.flight()).thenReturn(flight);
        when(plugin.database()).thenReturn(database);
        var meta = mock(io.papermc.paper.plugin.configuration.PluginMeta.class);
        when(plugin.getPluginMeta()).thenReturn(meta);
        var command = mock(Command.class);
        when(command.getName()).thenReturn("flycredit");

        for (String alias : List.of("fc", "flycredit:fc")) {
            new FlyCreditCommands(plugin).onCommand(player, command, alias, new String[]{"0.30"});
        }
        for (String[] args : List.of(new String[]{}, new String[]{"on"}, new String[]{"on", "1"},
                new String[]{"0.00"}, new String[]{"1.60"}, new String[]{"1", "30"})) {
            new FlyCreditCommands(plugin).onCommand(player, command, "flycredit", args);
        }
        assertThrows(CreditException.class, () -> flight.start(player, 0));
        flush();
        assertFalse(flight.busy(id));
        assertFalse(allowFlight);
        assertEquals(60_000, account().available());
        verify(plugin, never()).report(any(), any());
    }
    @Test void pausedBarFollowsLanguageChangesWithoutSpendingCredit() throws Exception {
        flight = new FlightService(host, (uuid, location) -> allowed, time::get, p -> grounded, 20, 15, true, slowFall);
        grounded = true;
        when(player.locale()).thenReturn(Locale.ITALY);
        flight.start(player, 60_000);
        flush();
        verify(bar).setTitle(contains("In pausa"));

        when(player.locale()).thenReturn(Locale.FRENCH);
        for (int tick = 0; tick < 20; tick++) advance(50);
        verify(bar).setTitle(contains("Paused"));
        assertEquals(60_000L, flight.remaining(id));
    }

    @Test void fallingConsumesReservedTimeAndManualStopRefundsTheUnusedRemainder() throws Exception {
        grounded = true; flight.start(player, 60_000); flush();
        toggleFlight(false); advance(500);
        toggleFlight(true); advance(500); assertEquals(60_000, flight.remaining(id));
        grounded = false; flight.tick(); advance(5000);
        toggleFlight(false); flight.tick();
        advance(5000); assertEquals(50_000, flight.remaining(id));
        grounded = true; flight.tick(); advance(5000);
        flight.stopManually(player); flush();
        assertEquals(50_000, account().available()); assertEquals(10_000, account().used());
        assertFalse(allowFlight); assertTrue(failures.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"it-IT", "en-US"})
    void descentAndTakeoffShareOneClockWithTheBarAndSQLite(String locale) throws Exception {
        var slab = new BoundingBox(0, 64, 0, 1, 64.5, 1);
        var body = new BoundingBox(0.2, 70, 0.2, 0.8, 71.8, 0.8);
        when(player.getBoundingBox()).thenAnswer(call -> body.clone());
        when(player.getWorld()).thenReturn(world);
        var border = mock(WorldBorder.class);
        when(world.getWorldBorder()).thenReturn(border);
        when(border.isInside(any())).thenReturn(true);
        when(world.isChunkLoaded(anyInt(), anyInt())).thenReturn(true);
        when(player.wouldCollideUsing(any())).thenAnswer(call -> slab.overlaps(call.getArgument(0, BoundingBox.class)));
        when(player.locale()).thenReturn(Locale.forLanguageTag(locale));
        flight = new FlightService(host, (uuid, location) -> allowed, time::get, GroundProbe::isSupported, 1, 15, true, slowFall);
        flight.start(player, 10_000); flush();
        String active = locale.startsWith("it") ? "Volo" : "Flight";
        String paused = locale.startsWith("it") ? "In pausa" : "Paused";

        advance(1_000);
        toggleFlight(false);
        body.shift(0, -2, 0); advance(1_500);
        body.shift(0, 64.51 - body.getMinY(), 0); advance(500);
        assertEquals(7_000, flight.remaining(id));
        assertEquals(active + "  •  00:07", latestBarTitle());
        toggleFlight(true);
        body.shift(0, 0.75, 0); advance(750);
        toggleFlight(false);
        body.shift(0, 64.50001 - body.getMinY(), 0); advance(1_000);
        assertEquals(5_250, flight.remaining(id));
        assertEquals(active + "  •  00:06", latestBarTitle());
        verify(bar, never()).setColor(BarColor.WHITE);
        verify(bar).setProgress(0.525);
        flush();

        body.shift(0, 64.5 - body.getMinY(), 0); advance(250);
        assertEquals(paused + "  •  00:05", latestBarTitle());
        verify(bar).setColor(BarColor.WHITE);
        verify(bar).setProgress(0.5);
        flush();
        assertEquals(5_000, account().reserved());
        assertEquals(5_000, account().used());
        assertEquals(50_000, account().available());
        advance(2_000);
        assertEquals(5_000, flight.remaining(id));
        assertEquals(5_000, flight.usageSnapshot(id).remaining());

        // Stepping off the slab resumes the same reservation even with the fly key off.
        body.shift(2, 0, 0); flight.tick();
        assertEquals(active + "  •  00:05", latestBarTitle());
        advance(500); flight.stopManually(player); flush();
        assertEquals(54_500, account().available());
        assertEquals(5_500, account().used());
        assertEquals(0, account().reserved());
        verify(bar).removeAll();
        assertTrue(failures.isEmpty());
    }

    private List<String> ownInfoLines() throws Exception {
        clearInvocations(player);

        var plugin = mock(FlyCreditPlugin.class, withSettings().mockMaker(MockMakers.INLINE));
        when(plugin.flight()).thenReturn(flight);
        when(plugin.database()).thenReturn(database);
        var server = mock(Server.class);
        when(plugin.getServer()).thenReturn(server);
        when(server.getPlayer(id)).thenReturn(player);
        doAnswer(call -> { main.add(call.getArgument(0, Runnable.class)); return null; }).when(plugin).onMain(any());
        var command = mock(Command.class);
        when(command.getName()).thenReturn("flycredit");
        new FlyCreditCommands(plugin).onCommand(player, command, "flycredit", new String[]{"info"});
        flush();
        return ChatOutput.plain(ChatOutput.capture(player)).lines().toList();
    }

    private String latestBarTitle() {
        var titles = ArgumentCaptor.forClass(String.class);
        verify(bar, atLeastOnce()).setTitle(titles.capture());
        return ChatColor.stripColor(titles.getValue());
    }

    @Test void rapidAbilityTogglesBetweenTicksDoNotLoseOrDoubleChargeTime() throws Exception {
        flight.start(player, 10_000); flush();
        for (int pair = 1; pair <= 80; pair++) {
            time.addAndGet(5_125_000); toggleFlight(false);
            time.addAndGet(7_375_000); toggleFlight(true);
            if (pair % 4 == 0) flight.tick();
        }
        assertEquals(9_000, flight.remaining(id));
        flight.stopManually(player); flush();
        assertEquals(1_000, account().used());
        assertEquals(59_000, account().available());
    }

    @Test void runningOutDuringAnUnsupportedFallSettlesOnceAndKeepsAutomaticProtection() throws Exception {
        flight.start(player, 1_000); flush();
        toggleFlight(false);
        when(player.isInsideVehicle()).thenReturn(true);
        flight.tick(); advance(500);
        assertEquals(500, flight.remaining(id));
        when(player.isInsideVehicle()).thenReturn(false);
        advance(750); flush();
        assertFalse(flight.busy(id));
        assertFalse(allowFlight);
        assertEquals(1_000, account().used());
        assertEquals(0, account().reserved());
        assertEquals(59_000, account().available());
        verify(impact(flight.landings())).setCancelled(true);
        verify(impact(flight.landings()), never()).setCancelled(true);
    }
    @Test void cancelledActivationAndNewActivationRemainIndependent() throws Exception {
        flight.start(player, 60_000);
        flight.stop(player, null);
        flight.start(player, 30_000);
        flush();
        assertTrue(flight.active(id)); assertTrue(allowFlight);
        assertEquals(30_000, flight.remaining(id));
        assertEquals(30_000, account().reserved()); assertEquals(30_000, account().available());
        assertTrue(failures.isEmpty());
    }
    @Test void logoutBeforeActivationCallbackRefundsWithoutEnablingFlight() throws Exception {
        flight.start(player, 60_000); online = false; flight.stop(player, null); flush();
        assertFalse(allowFlight); assertFalse(flight.busy(id)); assertEquals(60_000, account().available());
    }
    @Test void destinationOutsideClaimEndsActiveAndPendingSessions() throws Exception {
        flight.start(player, 60_000); flush(); advance(1000);
        allowed = false;
        deliverMove(new PlayerMoveEvent(player, new Location(world, 0, 70, 0), new Location(world, 1, 70, 0)));
        flush();
        assertFalse(allowFlight); assertEquals(59_000, account().available());
        allowed = true; flight.start(player, 59_000); allowed = false;
        deliverMove(new PlayerMoveEvent(player, new Location(world, 0, 70, 0), new Location(world, 1, 70, 0)));
        flush(); assertFalse(flight.busy(id)); assertEquals(59_000, account().available());
    }
    @Test void trustRevocationIsDetectedWhileStationary() throws Exception {
        flight.start(player, 60_000); flush(); allowed = false;
        for (int i = 0; i < 5; i++) advance(50);
        flush(); assertFalse(allowFlight); assertFalse(flight.active(id));
        assertEquals(59_750, account().available());
    }
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aLateQuitFromAnotherConnectionCannotCancelTheCurrentReservation(boolean active) throws Exception {
        flight.start(player, 8_000);
        if (active) flush();
        var previous = mock(Player.class);
        when(previous.getUniqueId()).thenReturn(id);
        var quit = new PlayerQuitEvent(previous, net.kyori.adventure.text.Component.empty(), PlayerQuitEvent.QuitReason.DISCONNECTED);
        flight.quit(quit);
        flush();
        assertTrue(flight.active(id));
        assertTrue(allowFlight);
        advance(600);
        flight.stopManually(player); flush();
        assertEquals(600, account().used());
        assertEquals(59_400, account().available());
        assertTrue(failures.isEmpty());
    }

    @Test void closingAFlightDuringItsFirstGroundCheckCannotLeaveAnOrphanBar() throws Exception {
        var once = new java.util.concurrent.atomic.AtomicBoolean();
        flight = new FlightService(host, (uuid, at) -> true, time::get, p -> {
            if (once.compareAndSet(false, true)) flight.stopManually(p);
            return false;
        }, 20, 15, true, slowFall);
        flight.start(player, 5_000); flush();
        assertFalse(flight.busy(id));
        verify(bar, never()).addPlayer(player);
        assertEquals(60_000, account().available());
    }

    @Test void stoppingBothPlayersInsideOneGroundCheckSettlesEachFlightExactlyOnce() throws Exception {
        var other = mock(Player.class);
        UUID otherId = UUID.randomUUID();
        when(other.getUniqueId()).thenReturn(otherId);
        when(other.getGameMode()).thenReturn(GameMode.SURVIVAL);
        when(other.isOnline()).thenReturn(true);
        when(other.hasPermission("flycredit.use")).thenReturn(true);
        when(other.getLocation()).thenReturn(new Location(world, 4, 70, 0));
        var otherData = mock(PersistentDataContainer.class);
        when(other.getPersistentDataContainer()).thenReturn(otherData);
        var otherGrant = new java.util.concurrent.atomic.AtomicBoolean();
        when(other.getAllowFlight()).thenAnswer(call -> otherGrant.get());
        doAnswer(call -> { otherGrant.set(call.getArgument(0)); return null; }).when(other).setAllowFlight(anyBoolean());
        database.submit(store -> store.addCredit(otherId, 7_000, "test")).join();
        var stopDuringTick = new java.util.concurrent.atomic.AtomicBoolean();
        var server = mock(FlightService.Host.class, org.mockito.AdditionalAnswers.delegatesTo(host));
        doReturn(other).when(server).onlinePlayer(otherId);
        flight = new FlightService(server, (uuid, at) -> true, time::get, p -> {
            if (stopDuringTick.getAndSet(false)) flight.stopAll(false);
            return false;
        }, 20, 15, true, slowFall);
        flight.start(player, 3_000); flight.start(other, 3_000); flush();
        stopDuringTick.set(true);
        advance(750); flush();
        for (var owner : List.of(id, otherId)) {
            var row = database.critical(store -> store.account(owner)).join();
            assertEquals(750, row.used()); assertEquals(0, row.reserved());
            assertFalse(flight.busy(owner));
        }
        assertEquals(59_250, account().available());
        assertTrue(failures.isEmpty());
    }

    @Test void anImpactInsideTheWindowStaysProtectedDuringSlowEffectCleanup() {
        var effect = mock(FallProtection.SlowFall.class);
        var protection = new FallProtection(time::get, p -> false, uuid -> player, 1, effect);
        protection.grantOnArrival(player);
        playerData.put(NamespacedKey.fromString("flycredit:fall_owns_effect"), (byte) 1);
        doAnswer(call -> { time.addAndGet(50_000_000); return null; }).when(effect).remove(eq(player), anyInt());
        time.set(990_000_000);
        verify(impact(protection)).setCancelled(true);
        verify(impact(protection), never()).setCancelled(true);
    }

    @Test void anOldConnectionCannotConsumeTheCurrentPlayersOneLanding() {
        var previous = mock(Player.class);
        when(previous.getUniqueId()).thenReturn(id);
        when(previous.getPersistentDataContainer()).thenReturn(mock(PersistentDataContainer.class));
        flight.landings().grantOnArrival(player);
        var oldFall = mock(EntityDamageEvent.class);
        when(oldFall.getEntity()).thenReturn(previous);
        when(oldFall.getCause()).thenReturn(EntityDamageEvent.DamageCause.FALL);
        flight.landings().fall(oldFall);
        verify(oldFall, never()).setCancelled(true);
        verify(impact(flight.landings())).setCancelled(true);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aReplacementConnectionSettlesTheOldRequestBeforeRestoringPlayerState(boolean activated) throws Exception {
        var server = mock(FlightService.Host.class, org.mockito.AdditionalAnswers.delegatesTo(host));
        flight = new FlightService(server, (uuid, at) -> true, time::get, p -> grounded, 20, 15, false, slowFall);
        flight.start(player, 4_000);
        if (activated) { flush(); time.set(250_000_000); }
        var replacement = mock(Player.class);
        var data = mock(PersistentDataContainer.class);
        var key = NamespacedKey.fromString("flycredit:granted_flight");
        when(replacement.getUniqueId()).thenReturn(id);
        when(replacement.getPersistentDataContainer()).thenReturn(data);
        when(replacement.getGameMode()).thenReturn(GameMode.SURVIVAL);
        when(replacement.getAllowFlight()).thenReturn(true);
        when(data.has(key)).thenReturn(true);
        when(data.has(key, PersistentDataType.BYTE)).thenReturn(true);
        when(data.get(key, PersistentDataType.BYTE)).thenReturn((byte) 1);
        doReturn(replacement).when(server).onlinePlayer(id);
        flight.restorePlayer(replacement);
        flush();
        assertFalse(flight.busy(id));
        verify(replacement).setAllowFlight(false);
        assertEquals(activated ? 250 : 0, account().used());
        assertEquals(activated ? 59_750 : 60_000, account().available());
        assertEquals(0, account().reserved());
    }

    @Test void aLateJoinCallbackCannotSettleTheAlreadyConnectedPlayersFlight() throws Exception {
        flight.start(player, 2_000); flush();
        Player old = mock(Player.class);
        when(old.getUniqueId()).thenReturn(id);
        var data = mock(PersistentDataContainer.class);
        when(old.getPersistentDataContainer()).thenReturn(data);
        flight.restorePlayer(old);
        assertTrue(flight.active(id));
        assertEquals(2_000, account().reserved());
        verifyNoInteractions(data);
    }

    @Test void historicalNameLookupsCanSampleAnActiveFlightWithoutChangingItsMeter() throws Exception {
        assertTrue(flight.usageSnapshots().isEmpty());
        flight.start(player, 6_000); flush();
        time.set(875_000_000);
        var snapshot = flight.usageSnapshots();
        assertEquals(flight.usageSnapshot(id), snapshot.get(id));
        assertEquals(5_125, snapshot.get(id).remaining());
        flight.stopManually(player); flush();
        assertTrue(flight.usageSnapshots().isEmpty());
        assertEquals(5_125, snapshot.get(id).remaining());
        assertEquals(875, account().used());
    }

    @Test void aStartDuringClaimLookupCannotReplaceAnAlreadyAcceptedReservation() throws Exception {
        var entered = new java.util.concurrent.atomic.AtomicBoolean();
        flight = new FlightService(host, (uuid, at) -> {
            if (entered.compareAndSet(false, true)) flight.start(player, 2_000);
            return true;
        }, time::get, p -> false, 20, 15, false, slowFall);
        assertEquals("flight.busy", assertThrows(CreditException.class, () -> flight.start(player, 4_000)).key());
        flush();
        assertTrue(flight.active(id));
        assertEquals(2_000, account().reserved());
        advance(250); flight.stopManually(player); flush();
        assertEquals(59_750, account().available());
        assertEquals(250, account().used());
    }

    @Test void aCancelledPreflightCheckCannotClearAnIndependentLandingWindow() throws Exception {
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        flight = new FlightService(host, (uuid, at) -> {
            if (checks.incrementAndGet() == 2) {
                flight.stopManually(player);
                flight.landings().grantOnArrival(player);
            }
            return true;
        }, time::get, p -> false, 20, 15, false, slowFall);
        flight.start(player, 2_000); flush();
        assertFalse(flight.busy(id));
        assertEquals(60_000, account().available());
        verify(impact(flight.landings())).setCancelled(true);
    }

    @Test void anOldServiceCannotReserveTimeAfterShutdown() throws Exception {
        flight.start(player, 4_000); flush(); advance(350);
        flight.stopAll(true); flush();
        assertThrows(CreditException.class, () -> flight.start(player, 2_000));
        flush();
        assertFalse(flight.busy(id)); assertFalse(allowFlight);
        assertEquals(59_650, account().available()); assertEquals(350, account().used());
        assertEquals(0, account().reserved());
    }

    @Test void shutdownInsideAClaimLookupCannotQueueALateReservation() throws Exception {
        var first = new java.util.concurrent.atomic.AtomicBoolean(true);
        flight = new FlightService(host, (uuid, at) -> {
            if (first.getAndSet(false)) flight.stopAll(true);
            return true;
        }, time::get, p -> grounded, 20, 15, true, slowFall);
        assertThrows(CreditException.class, () -> flight.start(player, 1_000));
        flush();
        assertEquals(60_000, account().available());
        assertEquals(0, account().reserved());
        verify(bar, never()).addPlayer(any());
        assertFalse(flight.busy(id));
    }

    @Test void aRetiredJoinCallbackCannotConsumeProtectionSavedForTheNextEnable() throws Exception {
        flight.start(player, 4_000); flush(); advance(500);
        flight.stopAll(true); flush();
        var saved = Map.copyOf(playerData);
        flight.restorePlayer(player); flight.tick();
        assertEquals(saved, playerData);
        var current = afterRestart();
        verify(impact(current)).setCancelled(true);
        assertEquals(59_500, account().available());
    }

    @Test void exhaustingCreditCannotLeaveFlightEnabled() throws Exception {
        flight.start(player, 1000); flush(); advance(5000); flush();
        assertFalse(allowFlight); assertFalse(flight.active(id));
        assertEquals(59_000, account().available()); assertEquals(1000, account().used());
    }
    @Test void alreadyEnabledFlightFromAnotherPluginIsNotTakenOver() {
        allowFlight = true;
        assertThrows(CreditException.class, () -> flight.start(player, 60_000));
        assertTrue(allowFlight); assertFalse(flight.busy(id));
    }
    @Test void startErrorsIdentifyTheActualRestrictionWithoutReservingCredit() throws Exception {
        when(player.getGameMode()).thenReturn(GameMode.CREATIVE);
        assertEquals("flight.gameModeRequired",
                assertThrows(CreditException.class, () -> flight.start(player, 30_000)).key());
        when(player.getGameMode()).thenReturn(GameMode.SURVIVAL);
        allowed = false;
        assertEquals("flight.claimRequired",
                assertThrows(CreditException.class, () -> flight.start(player, 30_000)).key());
        when(player.hasPermission("flycredit.use")).thenReturn(false);
        assertEquals("command.permission",
                assertThrows(CreditException.class, () -> flight.start(player, 30_000)).key());
        assertEquals(60_000, account().available());
        assertFalse(flight.busy(id));
    }
    @Test void activationErrorAfterReservationIsRefundedByFailClosedShutdown() throws Exception {
        flight.start(player, 60_000);
        when(player.getLocation()).thenThrow(new IllegalStateException("claim plugin unavailable"));
        flush();
        assertFalse(allowFlight); assertEquals(60_000, account().available()); assertEquals(1, failures.size());
    }
    @Test void shutdownReleasesPendingReservationEvenIfMainCallbacksNeverRun() throws Exception {
        flight.start(player, 60_000);
        flight.stopAll(true);
        database.critical(s -> null).get(3, TimeUnit.SECONDS);
        assertEquals(60_000, account().available());
        assertFalse(allowFlight);
        flush(); assertEquals(60_000, account().available());
    }
    @Test void partialSessionLeavesOtherCreditTransferable() throws Exception {
        flight.start(player, 30_000); flush();
        UUID recipient = UUID.randomUUID();
        database.submit(s -> { s.transfer(id, recipient, 30_000); return null; }).get(3, TimeUnit.SECONDS);
        advance(1000); flight.stop(player, null); flush();
        assertEquals(29_000, account().available());
        assertEquals(30_000, database.submit(s -> s.account(recipient)).get(3, TimeUnit.SECONDS).available());
    }
    @Test void repeatedStartDoesNotToggleOrDoubleReserve() throws Exception {
        flight.start(player, 60_000);
        assertThrows(CreditException.class, () -> flight.start(player, 60_000));
        flush(); assertEquals(60_000, account().reserved());
        assertThrows(CreditException.class, () -> flight.start(player, 60_000));
        assertTrue(flight.active(id));
    }
    @Test void checkpointThenStopKeepsExactUsedTotal() throws Exception {
        flight.start(player, 60_000); flush();
        for (int i = 0; i < 20; i++) advance(50);
        flush(); assertEquals(1000, account().used());
        advance(250); flight.stop(player, null); flush();
        assertEquals(1250, account().used()); assertEquals(58_750, account().available());
    }
    @Test void flightFlagExceptionCannotSkipRefundOrLeaveAllowFlightEnabled() throws Exception {
        flight.start(player, 60_000); flush(); advance(1000);
        doThrow(new IllegalStateException("simulated plugin failure")).when(player).setFlying(false);
        assertThrows(IllegalStateException.class, () -> flight.stop(player, null));
        flush();
        assertFalse(allowFlight); assertEquals(59_000, account().available()); assertEquals(1000, account().used());
    }
    @Test void usePermissionRevocationStopsAndSettlesTheSession() throws Exception {
        flight.start(player, 60_000); flush();
        when(player.hasPermission("flycredit.use")).thenReturn(false);
        for (int i = 0; i < 5; i++) advance(50);
        flush(); assertFalse(allowFlight); assertEquals(59_750, account().available());
    }
    @Test void fallProtectionCancelsOnlyOneFall() throws Exception {
        flight.start(player, 60_000); flush(); flight.stop(player, null); flush();
        var first = mock(org.bukkit.event.entity.EntityDamageEvent.class);
        var second = mock(org.bukkit.event.entity.EntityDamageEvent.class);
        for (var event : List.of(first, second)) {
            when(event.getEntity()).thenReturn(player);
            when(event.getCause()).thenReturn(org.bukkit.event.entity.EntityDamageEvent.DamageCause.FALL);
            flight.landings().fall(event);
        }
        verify(first).setCancelled(true); verify(second, never()).setCancelled(true);
    }
    @Test void fallProtectionExpires() throws Exception {
        flight.start(player, 60_000); flush(); flight.stop(player, null); flush(); advance(16_000);
        var event = mock(org.bukkit.event.entity.EntityDamageEvent.class);
        when(event.getEntity()).thenReturn(player);
        when(event.getCause()).thenReturn(org.bukkit.event.entity.EntityDamageEvent.DamageCause.FALL);
        flight.landings().fall(event); verify(event, never()).setCancelled(true);
    }
    @ParameterizedTest
    @ValueSource(strings = {"off", "stop"})
    void manualStopRefundsCreditAndAllowsNormalFallDamage(String action) throws Exception {
        flight.start(player, 60_000);
        flush();
        advance(1000);
        var plugin = mock(FlyCreditPlugin.class, withSettings().mockMaker(MockMakers.INLINE));
        when(plugin.flight()).thenReturn(flight);
        var command = mock(Command.class);
        when(command.getName()).thenReturn("flycredit");
        new FlyCreditCommands(plugin).onCommand(player, command, "flycredit", new String[]{action});
        flush();

        assertFalse(allowFlight);
        assertFalse(flight.busy(id));
        assertEquals(59_000, account().available());
        assertEquals(1000, account().used());
        verify(player, never()).setFallDistance(0);
        verify(impact(flight.landings()), never()).setCancelled(true);
        flight.landings().suspend(player);
        assertEquals(0, slowTicks);
        assertTrue(playerData.isEmpty());
        verify(impact(afterRestart()), never()).setCancelled(true);
    }
    @Test void cancellingAnUnstartedReservationPreservesThePreviousFlightsOneLanding() throws Exception {
        flight.start(player, 1_000); flush(); advance(1_000); flush();
        assertTrue(flight.landings().tracks(player));
        flight.start(player, 2_000); flight.stopManually(player); flush();
        assertEquals(59_000, account().available()); assertEquals(1_000, account().used());
        verify(impact(flight.landings())).setCancelled(true);
        verify(impact(flight.landings()), never()).setCancelled(true);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 2_000_000_000L})
    void restoringAFlightMarkerNeverRenewsAnAlreadySavedAllowance(long saved) throws Exception {
        playerData.put(NamespacedKey.fromString("flycredit:granted_flight"), (byte)1);
        playerData.put(NamespacedKey.fromString("flycredit:fall_remaining_ns"), saved);
        allowFlight = flying = true;
        flight.restorePlayer(player);
        assertFalse(allowFlight); assertFalse(flying);
        assertEquals(saved > 0, flight.landings().tracks(player));
        advance(2_001);
        verify(impact(flight.landings()), never()).setCancelled(true);
        assertTrue(playerData.isEmpty());
        assertEquals(60_000, account().available());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aNativeModeChangeCancelledAfterTheListenerCannotLeaveUnmeteredFlight(boolean stopping) throws Exception {
        flight.start(player, 5_000); flush(); advance(750);
        var event = new PlayerGameModeChangeEvent(player, GameMode.CREATIVE, PlayerGameModeChangeEvent.Cause.COMMAND, null);
        flight.gameMode(event);
        event.setCancelled(true);
        if (stopping) flight.stopAll(true);
        else {
            advance(50);
            assertTrue(flight.active(id)); assertTrue(allowFlight); assertTrue(flying);
            advance(250); flight.stopManually(player);
        }
        flush();
        long used = stopping ? 750 : 1_050;
        assertFalse(allowFlight); assertFalse(flying);
        assertFalse(flight.active(id)); assertEquals(60_000 - used, account().available());
        assertEquals(used, account().used()); assertEquals(0, account().reserved());
    }

    @ParameterizedTest
    @ValueSource(strings = {"balance", "all", "remaining"})
    void readsBetweenAModeChangeAndTheNextTickUseTheSettledBalance(String read) throws Exception {
        flight.start(player, 5_000); flush(); advance(750);
        flight.gameMode(new PlayerGameModeChangeEvent(player, GameMode.CREATIVE, PlayerGameModeChangeEvent.Cause.COMMAND, null));
        when(player.getGameMode()).thenReturn(GameMode.CREATIVE);
        time.addAndGet(1_250_000_000L);
        switch (read) {
            case "balance" -> assertNull(flight.usageSnapshot(id));
            case "all" -> assertTrue(flight.usageSnapshots().isEmpty());
            case "remaining" -> assertEquals(0, flight.remaining(id));
        }
        assertEquals(750, account().used()); assertEquals(59_250, account().available());
        assertTrue(allowFlight); assertTrue(flying);
    }

    @Test void aConfirmedModeChangeIsBilledAtTheEventEvenIfTheNextTickIsLate() throws Exception {
        flight.start(player, 5_000); flush(); advance(750);
        flight.gameMode(new PlayerGameModeChangeEvent(player, GameMode.SPECTATOR, PlayerGameModeChangeEvent.Cause.COMMAND, null));
        when(player.getGameMode()).thenReturn(GameMode.SPECTATOR);
        advance(2_000); flush();
        assertTrue(allowFlight); assertTrue(flying); assertFalse(flight.active(id));
        assertTrue(playerData.isEmpty());
        assertEquals(750, account().used()); assertEquals(59_250, account().available());
    }

    @Test void cancellingAPendingFlightCannotCreateLandingProtection() throws Exception {
        flight.start(player, 60_000);
        flight.stopManually(player);
        flush();
        assertFalse(allowFlight);
        assertEquals(60_000, account().available());
        verify(impact(flight.landings()), never()).setCancelled(true);
        assertTrue(playerData.isEmpty());
    }
    @Test void compactBarShowsAConsistentClockPauseAndRemainingFraction() throws Exception {
        flight = new FlightService(host, (uuid, location) -> allowed, time::get, p -> grounded, 20, 15, true, slowFall);
        when(player.locale()).thenReturn(Locale.ITALY);
        flight.start(player, 10_000);
        flush();
        var titles = ArgumentCaptor.forClass(String.class);
        verify(bar).setTitle(titles.capture());
        assertEquals("Volo  •  00:10", ChatColor.stripColor(titles.getValue()));
        verify(bar).setProgress(1.0);

        for (int i = 0; i < 5; i++) advance(100);
        verify(bar).setProgress(0.95);
        verify(bar, times(1)).setTitle(anyString());
        grounded = true;
        for (int i = 0; i < 5; i++) advance(100);
        verify(bar, atLeastOnce()).setTitle(titles.capture());
        assertEquals("In pausa  •  00:10", ChatColor.stripColor(titles.getValue()));
        verify(bar).setColor(BarColor.WHITE);
        long remaining = flight.remaining(id);
        for (int i = 0; i < 10; i++) advance(100);
        assertEquals(remaining, flight.remaining(id));

        grounded = false;
        for (int i = 0; i < 5; i++) advance(100);
        verify(bar, atLeastOnce()).setTitle(titles.capture());
        assertTrue(ChatColor.stripColor(titles.getValue()).startsWith("Volo"));
        flight.stopManually(player);
        flush();
        verify(bar).removeAll();
    }
    private EntityDamageEvent impact(FallProtection protection) {
        var event = mock(EntityDamageEvent.class);
        when(event.getEntity()).thenReturn(player);
        when(event.getCause()).thenReturn(EntityDamageEvent.DamageCause.FALL);
        protection.fall(event);
        return event;
    }
    private FallProtection afterRestart() {
        var restored = new FallProtection(time::get, p -> grounded, uuid -> player, 15, slowFall);
        restored.resume(player);
        return restored;
    }
    @Test void exhaustedCreditProtectsOnlyTheFirstImpact() throws Exception {
        flight.start(player, 1000); flush(); advance(1000); flush();
        assertFalse(allowFlight);
        verify(impact(flight.landings())).setCancelled(true);
        verify(impact(flight.landings()), never()).setCancelled(true);
    }
    @Test void normalShutdownAndRestartShareOneLandingWithSlowFalling() throws Exception {
        flight.start(player, 60_000); flush(); advance(1000);
        flight.stopAll(true); flush();
        assertEquals(300, slowTicks); assertEquals(59_000, account().available());
        var restored = afterRestart();
        verify(impact(restored)).setCancelled(true);
        assertEquals(0, slowTicks); assertTrue(playerData.isEmpty());
        verify(impact(restored), never()).setCancelled(true);
        verify(impact(afterRestart()), never()).setCancelled(true);
    }
    @Test void harmlessLandingAfterLogoutConsumesProtectionBeforeSecondDrop() throws Exception {
        flight.start(player, 60_000); flush();
        var quit = new PlayerQuitEvent(player, net.kyori.adventure.text.Component.empty(), PlayerQuitEvent.QuitReason.DISCONNECTED);
        flight.quit(quit); flush(); assertEquals(300, slowTicks);
        var restored = afterRestart();
        grounded = true; restored.tick(time.get());
        grounded = false; assertEquals(0, slowTicks);
        verify(impact(restored), never()).setCancelled(true);
    }
    @Test void repeatedReconnectsKeepOnlyTheRemainingOnlineTime() throws Exception {
        flight.start(player, 60_000); flush(); flight.stop(player, null); flush();
        advance(9000); flight.landings().suspend(player);
        assertEquals(120, slowTicks);
        var next = afterRestart();
        time.addAndGet(5_000_000_000L); next.suspend(player); next.suspend(player);
        var last = afterRestart();
        time.addAndGet(1_000_000_000L); last.tick(time.get());
        assertEquals(0, slowTicks);
        verify(impact(last), never()).setCancelled(true);
    }
    @Test void aLongerSlowFallingEffectAppliedOfflineSurvivesCleanup() throws Exception {
        flight.start(player, 1_000); flush(); advance(1_000); flush();
        advance(10_000); flight.landings().suspend(player);
        assertEquals(100, slowTicks);
        slowTicks = 110; // A different effect installed while the plugin was not listening.
        var current = afterRestart();
        verify(impact(current)).setCancelled(true);
        assertEquals(110, slowTicks);
        assertTrue(playerData.isEmpty());
    }

    @Test void aClearDuringPotionApplicationLeavesNeitherAnOrphanEffectNorAnOwnershipMarker() {
        var effect = mock(FallProtection.SlowFall.class);
        var landing = new FallProtection(time::get, p -> false, uuid -> player, 15, effect);
        when(effect.apply(player, 300)).thenAnswer(call -> { landing.clear(player); return true; });
        landing.grant(player); landing.suspend(player);
        verify(effect).remove(player, 300);
        assertTrue(playerData.isEmpty());
        verify(impact(landing), never()).setCancelled(true);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "120,0,false,false,false,true", "1,0,false,false,false,true", "121,0,false,false,false,false",
            "-1,0,false,false,false,false", "0,0,false,false,false,false", "119,1,false,false,false,false",
            "119,0,true,false,false,false", "119,0,false,true,false,false", "119,0,false,false,true,false"})
    void onlyTheExpectedPotionCanBeRemoved(int duration, int amplifier, boolean ambient,
                                           boolean particles, boolean icon, boolean matches) {
        var active = mock(org.bukkit.potion.PotionEffect.class, withSettings().mockMaker(MockMakers.INLINE));
        when(active.getDuration()).thenReturn(duration); when(active.getAmplifier()).thenReturn(amplifier);
        when(active.isAmbient()).thenReturn(ambient); when(active.hasParticles()).thenReturn(particles);
        when(active.hasIcon()).thenReturn(icon);
        assertEquals(matches, FallProtection.matchesGrant(active, 120));
        assertFalse(FallProtection.matchesGrant(null, 120));
    }

    @Test void unrelatedSlowFallingIsPreservedAfterLanding() throws Exception {
        slowTicks = 2400; // Existing effect from a potion or another plugin.
        flight.start(player, 60_000); flush(); flight.stopAll(true); flush();
        var restored = afterRestart();
        grounded = true; restored.tick(time.get());
        assertEquals(2400, slowTicks); assertTrue(playerData.isEmpty());
        verify(impact(restored), never()).setCancelled(true);
    }
    @Test void aJumpFollowingASafeLandingCannotCarryProtectionToTheNextDrop() throws Exception {
        flight.start(player, 60_000); flush(); flight.stopAll(true); flush();
        var restored = afterRestart();
        var jump = new com.destroystokyo.paper.event.player.PlayerJumpEvent(player, player.getLocation(), player.getLocation());
        restored.jump(jump);
        assertEquals(0, slowTicks); verify(impact(restored), never()).setCancelled(true);
    }

    @Test void aStopDuringTakeoffCleanupCannotRestoreFlightAfterItsReservationWasReturned() throws Exception {
        var effect = mock(FallProtection.SlowFall.class);
        flight = new FlightService(host, (uuid, at) -> allowed, time::get, p -> grounded, 20, 15, true, effect);
        playerData.put(NamespacedKey.fromString("flycredit:fall_owns_effect"), (byte) 1);
        doAnswer(call -> { flight.stopManually(player); return null; }).when(effect).remove(eq(player), anyInt());

        flight.start(player, 9_000);
        flush();
        assertFalse(flight.busy(id));
        assertFalse(allowFlight);
        assertFalse(flying);
        assertFalse(playerData.containsKey(NamespacedKey.fromString("flycredit:granted_flight")));
        verify(bar, never()).addPlayer(player);
        assertEquals(60_000, account().available());
        assertEquals(0, account().used());
    }

    @Test void takeoffCleanupRespectsANewIndependentFlightGrant() throws Exception {
        var effect = mock(FallProtection.SlowFall.class);
        flight = new FlightService(host, (uuid, at) -> allowed, time::get, p -> grounded, 20, 15, true, effect);
        playerData.put(NamespacedKey.fromString("flycredit:fall_owns_effect"), (byte) 1);
        doAnswer(call -> { allowFlight = true; return null; }).when(effect).remove(eq(player), anyInt());
        flight.start(player, 9_000);
        flush();
        assertFalse(flight.busy(id));
        assertTrue(allowFlight);
        verify(player, never()).setFlying(true);
        assertEquals(60_000, account().available());
    }

    @ParameterizedTest
    @ValueSource(longs = {999_999_999L, 1_000_000_000L, 1_500_000_000L})
    void offUsesTheActualExpiryInstantEvenBeforeTheNextTick(long stopAt) throws Exception {
        flight.start(player, 1_000);
        flush();
        clearInvocations(player);
        time.set(stopAt);
        flight.stopManually(player);
        flush();
        boolean expired = stopAt >= 1_000_000_000L;
        var damage = impact(flight.landings());
        verify(damage, times(expired ? 1 : 0)).setCancelled(true);
        String message = ChatOutput.plain(ChatOutput.capture(player));
        assertTrue(message.contains(expired ? "has run out" : "Unused time returned"));
        assertEquals(expired ? 1_000 : 999, account().used());
        assertEquals(expired ? 59_000 : 59_001, account().available());
    }

    @Test void aCancelledRequestStillReportsAStorageFailureToTheServer() {
        var transition = new CompletableFuture<Long>();
        var backend = mock(DatabaseWorker.class, withSettings().mockMaker(MockMakers.INLINE));
        doReturn(transition).when(backend).submit(any());
        var owner = mock(FlightService.Host.class);
        when(owner.database()).thenReturn(backend);
        doAnswer(call -> { call.getArgument(0, Runnable.class).run(); return null; }).when(owner).onMain(any());
        var service = new FlightService(owner, (uuid, at) -> true, time::get, p -> false, 20, 15, false, slowFall);
        service.start(player, 1_000);
        service.stop(player, null);
        var error = new java.sql.SQLException("Storage unavailable");
        transition.completeExceptionally(error);
        verify(owner).failClosed(error);
        verify(owner, never()).report(any(), any());
        verify(player, never()).setAllowFlight(true);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aSafeLandingBetweenTicksUsesTheProtectionEvenWhenTheNextDropStartsImmediately(boolean teleport) {
        when(player.getWorld()).thenReturn(world);
        when(player.getBoundingBox()).thenAnswer(call -> new BoundingBox(.2, 64, .2, .8, 65.8, .8));
        when(player.getX()).thenReturn(.5); when(player.getY()).thenReturn(64.0); when(player.getZ()).thenReturn(.5);
        when(world.isChunkLoaded(0, 0)).thenReturn(true);
        var floor = new BoundingBox(0, 63, 0, 1, 64, 1);
        when(player.wouldCollideUsing(any())).thenAnswer(call -> floor.overlaps(call.getArgument(0, BoundingBox.class)));
        var air = new Location(world, .5, 65, .5);
        var landing = new Location(world, .5, 64, .5);
        var nextDrop = new Location(world, 2, 64, .5);
        flight.landings().grantOnArrival(player);
        deliverMove(new PlayerMoveEvent(player, air, landing));
        if (teleport) deliverMove(new org.bukkit.event.player.PlayerTeleportEvent(player, landing, nextDrop));
        else deliverMove(new PlayerMoveEvent(player, landing, nextDrop));
        verify(impact(flight.landings()), never()).setCancelled(true);

        flight.landings().grantOnArrival(player);
        deliverMove(new PlayerMoveEvent(player, air, landing));
        verify(impact(flight.landings())).setCancelled(true);
    }

    @Test void unrecognizedOwnershipMarkersCannotRemoveIndependentFlightOrPotionEffects() {
        var flightKey = NamespacedKey.fromString("flycredit:granted_flight");
        var potionKey = NamespacedKey.fromString("flycredit:fall_owns_effect");
        flying = allowFlight = true;
        slowTicks = 230;
        for (Object invalid : List.of((byte) 0, (byte) 2, "1")) {
            playerData.put(flightKey, invalid);
            playerData.put(potionKey, invalid);
            flight.restorePlayer(player);
            flight.landings().clear(player);
            assertTrue(flying);
            assertTrue(allowFlight);
            assertEquals(230, slowTicks);
            assertTrue(playerData.isEmpty());
        }
    }

    @Test void shutdownSuspendsEveryOtherPlayersProtectionIfOnePlayerCannotBeSaved() {
        var ids = List.of(new UUID(3, 1), new UUID(3, 2), new UUID(3, 3));
        var players = new HashMap<UUID, Player>();
        var failing = new java.util.concurrent.atomic.AtomicBoolean(true);
        var saved = new java.util.concurrent.atomic.AtomicInteger();
        for (UUID id : ids) {
            Player p = mock(Player.class);
            var data = mock(PersistentDataContainer.class);
            when(p.getUniqueId()).thenReturn(id);
            when(p.getPersistentDataContainer()).thenAnswer(call -> {
                if (failing.getAndSet(false)) throw new IllegalStateException("Unavailable player save");
                return data;
            });
            doAnswer(call -> { saved.incrementAndGet(); return null; }).when(data)
                    .set(any(NamespacedKey.class), eq(PersistentDataType.LONG), anyLong());
            players.put(id, p);
        }
        var protection = new FallProtection(time::get, p -> false, players::get, 15, mock(FallProtection.SlowFall.class));
        players.values().forEach(protection::grantOnArrival);
        assertThrows(IllegalStateException.class, protection::suspendAll);
        assertEquals(players.size() - 1, saved.get());
    }

    @Test void ordinaryMovementWithNoSessionOrProtectionSkipsGeometryAndDestinationLookups() {
        var move = mock(PlayerMoveEvent.class, withSettings().mockMaker(MockMakers.INLINE));
        when(move.getPlayer()).thenReturn(player);
        flight.move(move);
        verify(move, never()).hasChangedPosition();
        verify(move, never()).getTo();
        verify(player, never()).getBoundingBox();
    }

    @Test void cancellingDuringAnAbilityUpdateCannotRestartThePlayerOrAttachTheBar() throws Exception {
        flight = new FlightService(host, (uuid, at) -> allowed, time::get, p -> grounded, 20, 15, true, slowFall);
        doAnswer(call -> {
            allowFlight = call.getArgument(0);
            if (allowFlight) flight.stopManually(player);
            return null;
        }).when(player).setAllowFlight(anyBoolean());
        flight.start(player, 4_000);
        flush();
        verify(player, never()).setFlying(true);
        verify(bar, never()).addPlayer(player);
        assertFalse(allowFlight);
        assertFalse(flight.busy(id));
        assertEquals(60_000, account().available());
        assertEquals(0, account().reserved());
    }

    @Test void simultaneousFlightsKeepIndependentClocksBarsAndRefundsOnOneScheduler() throws Exception {
        int count = 24;
        var clients = new ArrayList<Player>();
        var supported = new HashSet<Player>();
        var grants = new ArrayList<java.util.concurrent.atomic.AtomicBoolean>();
        var bars = new ArrayList<BossBar>();
        var multi = mock(FlightService.Host.class, org.mockito.AdditionalAnswers.delegatesTo(host));
        doAnswer(call -> { var created = mock(BossBar.class); bars.add(created); return created; }).when(multi).createFlightBar();
        flight = new FlightService(multi, (uuid, at) -> true, time::get, supported::contains, 1, 15, true, slowFall);
        for (int i = 0; i < count; i++) {
            UUID uuid = new UUID(11, i + 1);
            Player p = mock(Player.class);
            var data = mock(PersistentDataContainer.class);
            var granted = new java.util.concurrent.atomic.AtomicBoolean();
            when(p.getUniqueId()).thenReturn(uuid);
            doReturn(p).when(multi).onlinePlayer(uuid);
            when(p.isOnline()).thenReturn(true);
            when(p.getGameMode()).thenReturn(GameMode.SURVIVAL);
            when(p.hasPermission("flycredit.use")).thenReturn(true);
            when(p.getLocation()).thenReturn(new Location(world, i + .5, 64, .5));
            when(p.getPersistentDataContainer()).thenReturn(data);
            when(data.has(any(NamespacedKey.class), eq(PersistentDataType.BYTE))).thenReturn(true);
            when(data.get(any(NamespacedKey.class), eq(PersistentDataType.BYTE))).thenReturn((byte) 1);
            when(p.getAllowFlight()).thenAnswer(call -> granted.get());
            doAnswer(call -> { granted.set(call.getArgument(0)); return null; }).when(p).setAllowFlight(anyBoolean());
            clients.add(p); grants.add(granted);
            if (i % 4 == 3) supported.add(p);
            database.submit(store -> store.addCredit(uuid, 8_000, "console")).join();
            flight.start(p, i % 4 == 0 ? 1_000 : 5_000);
        }
        flush();
        assertEquals(count, bars.size());
        supported.clear();
        advance(600);
        for (int i = 0; i < count; i++) {
            if (i % 4 == 1) flight.stopManually(clients.get(i));
            if (i % 4 == 2) flight.quit(new PlayerQuitEvent(clients.get(i), net.kyori.adventure.text.Component.empty(),
                    PlayerQuitEvent.QuitReason.DISCONNECTED));
        }
        advance(600); flush();
        time.addAndGet(300_000_000L);
        flight.stopAll(true); flush();
        for (int i = 0; i < count; i++) {
            Player p = clients.get(i);
            var row = database.submit(store -> store.account(p.getUniqueId())).join();
            long used = switch (i % 4) { case 0 -> 1_000; case 3 -> 900; default -> 600; };
            assertEquals(used, row.used());
            assertEquals(8_000 - used, row.available());
            assertEquals(0, row.reserved());
            assertFalse(grants.get(i).get());
            verify(bars.get(i)).addPlayer(p);
            verify(bars.get(i)).removeAll();
        }
        assertTrue(failures.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"permission", "connection", "native", "location", "death"})
    void aChangedEligibilityDuringTheFinalClaimLookupRefundsWithoutGrantingFlight(String change) throws Exception {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var server = mock(FlightService.Host.class, org.mockito.AdditionalAnswers.delegatesTo(host));
        flight = new FlightService(server, (uuid, at) -> {
            if (calls.incrementAndGet() == 2) {
                switch (change) {
                    case "permission" -> doReturn(false).when(player).hasPermission("flycredit.use");
                    case "connection" -> doReturn(mock(Player.class)).when(server).onlinePlayer(id);
                    case "native" -> doReturn(GameMode.CREATIVE).when(player).getGameMode();
                    case "location" -> doReturn(new Location(world, 32, 70, 0)).when(player).getLocation();
                    case "death" -> doReturn(true).when(player).isDead();
                    default -> throw new AssertionError(change);
                }
            }
            return true;
        }, time::get, p -> grounded, 1, 15, true, slowFall);
        flight.start(player, 4_000); flush();
        assertFalse(flight.busy(id)); assertFalse(allowFlight);
        verify(player, never()).setFlying(true);
        verify(bar, never()).addPlayer(player);
        assertEquals(60_000, account().available()); assertEquals(0, account().reserved());
        assertTrue(failures.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"create", "attach", "title", "progress", "remove"})
    void aSinglePlayersDisplayFailureLeavesFlightAndSettlementOperational(String fault) throws Exception {
        var server = mock(FlightService.Host.class, org.mockito.AdditionalAnswers.delegatesTo(host));
        RuntimeException failure = new IllegalStateException("Display unavailable");
        if (fault.equals("create")) doThrow(failure).when(server).createFlightBar();
        if (fault.equals("attach")) doThrow(failure).when(bar).addPlayer(player);
        if (fault.equals("remove")) doThrow(failure).when(bar).removeAll();
        flight = new FlightService(server, (uuid, at) -> true, time::get, p -> grounded, 1, 15, true, slowFall);
        flight.start(player, 5_000); flush();
        assertTrue(flight.active(id)); assertTrue(allowFlight);
        if (fault.equals("title")) doThrow(failure).when(bar).setTitle(anyString());
        if (fault.equals("progress")) doThrow(failure).when(bar).setProgress(anyDouble());
        advance(1_250); flush();
        assertTrue(flight.active(id)); assertEquals(3_750, flight.remaining(id));
        flight.stopManually(player); flush();
        assertEquals(1_250, account().used()); assertEquals(58_750, account().available());
        assertFalse(allowFlight); assertTrue(failures.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"water", "lava", "vehicle", "gliding", "climbing"})
    void anAutomaticStopAlreadyInASafeStateCannotProtectANewFall(String state) throws Exception {
        flight.start(player, 1_000); flush();
        switch (state) {
            case "water" -> when(player.isInWater()).thenReturn(true);
            case "lava" -> when(player.isInLava()).thenReturn(true);
            case "vehicle" -> when(player.isInsideVehicle()).thenReturn(true);
            case "gliding" -> when(player.isGliding()).thenReturn(true);
            case "climbing" -> when(player.isClimbing()).thenReturn(true);
            default -> throw new AssertionError(state);
        }
        time.set(500_000_000);
        flight.stop(player, "flight.accessLost"); flush();
        verify(impact(flight.landings()), never()).setCancelled(true);
        assertEquals(500, account().used());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void restoringAnOrphanedPotionMarkerCleansOnlyItsOwnEffect(boolean own) {
        playerData.put(NamespacedKey.fromString("flycredit:fall_owns_effect"), own ? (byte) 1 : (byte) 0);
        playerData.put(NamespacedKey.fromString("flycredit:fall_effect_ticks"), 30);
        slowTicks = 20;
        flight.restorePlayer(player);
        assertTrue(playerData.isEmpty());
        assertEquals(own ? 0 : 20, slowTicks);
    }

    @Test void retiringProtectionCannotCreateANewWindowDuringTheFinalPotionSave() {
        var effect = mock(FallProtection.SlowFall.class);
        var protection = new FallProtection(time::get, p -> false, uuid -> player, 15, effect);
        when(effect.apply(player, 300)).thenAnswer(call -> { protection.grantOnArrival(player); return true; });
        protection.grantOnArrival(player); protection.suspendAll();
        assertFalse(protection.tracks(player));
        var stored = Map.copyOf(playerData);
        assertEquals((byte) 1, stored.get(NamespacedKey.fromString("flycredit:fall_owns_effect")));
        protection.resume(player); protection.grant(player);
        verify(impact(protection), never()).setCancelled(true);
        assertEquals(stored, playerData);
    }

    private void floorAt64() {
        when(player.getWorld()).thenReturn(world);
        when(player.getX()).thenReturn(.5); when(player.getY()).thenReturn(65.0); when(player.getZ()).thenReturn(.5);
        when(player.getBoundingBox()).thenAnswer(call -> new BoundingBox(.2, 65, .2, .8, 66.8, .8));
        when(world.isChunkLoaded(0, 0)).thenReturn(true);
        var floor = new BoundingBox(0, 63, 0, 1, 64, 1);
        when(player.wouldCollideUsing(any())).thenAnswer(call -> floor.overlaps(call.getArgument(0, BoundingBox.class)));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aLaterCancelledOrRedirectedLandingNeverPausesTheAirborneReservation(boolean cancelled) throws Exception {
        var air = new Location(world, .5, 65, .5);
        var above = new Location(world, .5, 64.5, .5);
        var floor = new Location(world, .5, 64, .5);
        when(player.getLocation()).thenReturn(air); floorAt64();
        flight = new FlightService(host, (uuid, at) -> true, time::get, p -> grounded, 1, 15, true, slowFall);
        flight.start(player, 4_000); flush();
        time.set(1_000_000_000L);
        var move = new PlayerMoveEvent(player, air, floor);
        flight.move(move);
        assertEquals(3_000, flight.remaining(id)); // A listener may query the account during dispatch.
        if (cancelled) move.setCancelled(true);
        else { move.setTo(above); doReturn(above).when(player).getLocation(); }
        advance(500); flush();
        assertEquals(2_500, flight.remaining(id)); assertEquals(1_500, account().used());
        verify(bar, never()).setColor(BarColor.WHITE);
        flight.stopManually(player); flush();
        assertEquals(58_500, account().available());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aTeleportThatNeverLeftTheClaimKeepsTheSessionAndItsOriginalToken(boolean cancelled) throws Exception {
        var air = new Location(world, .5, 65, .5);
        var inside = new Location(world, .5, 66, .5);
        var outside = new Location(world, 30, 70, 1);
        when(player.getLocation()).thenReturn(air); floorAt64();
        flight = new FlightService(host, (uuid, at) -> at.getX() < 8, time::get, p -> grounded, 1, 15, true, slowFall);
        flight.start(player, 4_000); flush();
        UUID original = flight.usageSnapshot(id).session();
        time.set(800_000_000);
        var teleport = new org.bukkit.event.player.PlayerTeleportEvent(player, air, outside);
        flight.teleport(teleport);
        if (cancelled) teleport.setCancelled(true);
        else { teleport.setTo(inside); doReturn(inside).when(player).getLocation(); }
        advance(100); flush();
        assertTrue(allowFlight);
        assertEquals(original, flight.usageSnapshot(id).session()); assertEquals(900, account().used());
        assertEquals(3_100, account().reserved()); assertFalse(flight.landings().tracks(player));
    }

    @Test void aSlowClaimCheckDoesNotChargeForTimeAlreadyOnTheFloor() throws Exception {
        var air = new Location(world, .5, 65, .5);
        var floor = new Location(world, .5, 64, .5);
        when(player.getLocation()).thenReturn(air); floorAt64();
        flight = new FlightService(host, (uuid, at) -> {
            if (at.getY() == 64) time.addAndGet(800_000_000);
            return true;
        }, time::get, p -> grounded, 1, 15, true, slowFall);
        flight.start(player, 4_000); flush();
        time.set(1_000_000_000L);
        var move = new PlayerMoveEvent(player, air, floor);
        flight.move(move); doReturn(floor).when(player).getLocation(); grounded = true;
        assertEquals(3_000, flight.remaining(id));
        flight.stopManually(player); flush();
        assertEquals(1_000, account().used()); assertEquals(59_000, account().available());
    }

    @Test void expiryAndAccessLossOnTheSameTickReportTheActualSettlement() throws Exception {
        var server = mock(FlightService.Host.class, org.mockito.AdditionalAnswers.delegatesTo(host));
        flight = new FlightService(server, (uuid, at) -> allowed, time::get, p -> grounded, 20, 15, false, slowFall);
        flight.start(player, 1_000); flush();
        for (int tick = 0; tick < 4; tick++) advance(100);
        allowed = false; advance(600); flush();
        assertEquals(1_000, account().used());
        verify(server).message(player, "flight.exhausted");
        verify(server, never()).message(player, "flight.accessLost");
    }

    @Test void inspectingProvisionalTeleportCoordinatesCannotSettleAnotherPlayersAccount() throws Exception {
        var inside = new Location(world, .5, 65, .5); var proposed = new Location(world, 20, 70, .5);
        when(player.getLocation()).thenReturn(inside); floorAt64();
        flight = new FlightService(host, (uuid, at) -> at.getX() < 8, time::get, p -> grounded, 1, 15, true, slowFall);
        flight.start(player, 5_000); flush();
        var teleport = new org.bukkit.event.player.PlayerTeleportEvent(player, inside, proposed);
        flight.teleport(teleport);
        // A later listener can inspect the temporary coordinates, then cancel the event.
        doReturn(proposed).when(player).getLocation();
        assertNotNull(flight.usageSnapshot(id)); assertTrue(flight.usageSnapshots().containsKey(id));
        assertTrue(flight.active(id)); assertTrue(flight.busy(id));
        teleport.setCancelled(true); doReturn(inside).when(player).getLocation();
        advance(500); flush();
        assertTrue(allowFlight); assertEquals(500, account().used()); assertEquals(4_500, account().reserved());
    }

    @Test void aFallImpactBetweenTeleportAndSchedulerGetsExactlyOneLanding() throws Exception {
        var inside = new Location(world, .5, 65, .5); var outside = new Location(world, 20, 63, .5);
        when(player.getLocation()).thenReturn(inside); floorAt64();
        flight = new FlightService(host, (uuid, at) -> at.getX() < 8, time::get, p -> grounded, 1, 15, false, slowFall);
        flight.start(player, 5_000); flush();
        time.set(300_000_000);
        var teleport = new org.bukkit.event.player.PlayerTeleportEvent(player, inside, outside);
        flight.teleport(teleport); doReturn(outside).when(player).getLocation();
        var damage = mock(EntityDamageEvent.class);
        when(damage.getCause()).thenReturn(EntityDamageEvent.DamageCause.FALL);
        when(damage.getEntity()).thenReturn(player);
        flight.beforeFall(damage); flight.landings().fall(damage);
        verify(damage).setCancelled(true); verify(impact(flight.landings()), never()).setCancelled(true);
        flush(); assertFalse(allowFlight); assertEquals(300, account().used());
    }

    @Test void aCancelledTeleportWithAChangedReturnPositionChecksTheActualClaim() throws Exception {
        var original = new Location(world, .5, 65, .5);
        var rollback = new Location(world, 24, 65, .5);
        when(player.getLocation()).thenReturn(original); floorAt64();
        flight = new FlightService(host, (uuid, at) -> at.getX() < 8, time::get, p -> grounded, 1, 15, false, slowFall);
        flight.start(player, 6_000); flush();
        time.set(700_000_000);
        var event = new org.bukkit.event.player.PlayerTeleportEvent(player, original, original.clone().add(1, 0, 0));
        event.setCancelled(true);
        var handler = FlightService.class.getMethod("teleport", event.getClass()).getAnnotation(EventHandler.class);
        var listener = new org.bukkit.plugin.RegisteredListener(flight, (l, e) -> flight.teleport(event),
                handler.priority(), mock(org.bukkit.plugin.Plugin.class), handler.ignoreCancelled());
        listener.callEvent(event);
        event.setFrom(rollback); doReturn(rollback).when(player).getLocation();
        advance(150); flush();
        assertFalse(allowFlight); assertEquals(700, account().used());
        assertEquals(59_300, account().available()); assertEquals(0, account().reserved());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aDeathCancelledByALaterListenerKeepsTheReservation(boolean alreadyActive) throws Exception {
        flight.start(player, 4_000);
        if (alreadyActive) flush();
        time.set(300_000_000L);
        var death = mock(PlayerDeathEvent.class);
        when(death.getEntity()).thenReturn(player);
        flight.death(death);
        when(death.isCancelled()).thenReturn(true);
        flush(); advance(150); flush();
        assertTrue(allowFlight); assertTrue(flight.active(id));
        flight.stopManually(player); flush();
        assertEquals(alreadyActive ? 450 : 150, account().used());
        assertEquals(60_000 - account().used(), account().available());
        assertFalse(flight.landings().tracks(player));
    }

    @ParameterizedTest
    @ValueSource(strings = {"tick", "quit", "shutdown", "respawn", "publicStop", "manual", "replacement"})
    void aConfirmedDeathSettlesAtTheInstantOfDeathExactlyOnce(String boundary) throws Exception {
        var server = mock(FlightService.Host.class, org.mockito.AdditionalAnswers.delegatesTo(host));
        flight = new FlightService(server, (uuid, at) -> true, time::get, p -> grounded, 20, 15, false, slowFall);
        flight.start(player, 5_000); flush();
        time.set(700_000_000L);
        var death = mock(PlayerDeathEvent.class);
        when(death.getEntity()).thenReturn(player);
        flight.death(death);
        when(player.isDead()).thenReturn(true);
        time.set(1_500_000_000L);
        switch (boundary) {
            case "tick" -> flight.tick();
            case "publicStop" -> flight.stop(player, null);
            case "manual" -> flight.stopManually(player);
            case "replacement" -> {
                var next = mock(Player.class);
                when(next.getUniqueId()).thenReturn(id);
                when(next.getPersistentDataContainer()).thenReturn(mock(PersistentDataContainer.class));
                doReturn(next).when(server).onlinePlayer(id);
                flight.restorePlayer(next);
            }
            case "quit" -> flight.quit(new PlayerQuitEvent(player, net.kyori.adventure.text.Component.empty(), PlayerQuitEvent.QuitReason.DISCONNECTED));
            case "shutdown" -> flight.stopAll(true);
            case "respawn" -> {
                when(player.isDead()).thenReturn(false);
                flight.respawn(new org.bukkit.event.player.PlayerRespawnEvent(player, player.getLocation(), false, false, false, org.bukkit.event.player.PlayerRespawnEvent.RespawnReason.DEATH));
            }
            default -> throw new AssertionError(boundary);
        }
        flush();
        assertFalse(flight.busy(id)); assertFalse(allowFlight); assertFalse(flight.landings().tracks(player));
        assertEquals(700, account().used()); assertEquals(59_300, account().available()); assertEquals(0, account().reserved());
    }

    @Test void aCancelledDeathLeavesAnExistingAutomaticLandingAvailable() throws Exception {
        flight.start(player, 1_000); flush(); advance(1_000); flush();
        var death = mock(PlayerDeathEvent.class);
        when(death.getEntity()).thenReturn(player); flight.death(death);
        when(death.isCancelled()).thenReturn(true);
        advance(50);
        verify(impact(flight.landings())).setCancelled(true);
        assertEquals(1_000, account().used());
    }

    @Test void oneOrdinaryMovingTickUsesOnePhysicalGroundSampleAndOneClaimLookup() throws Exception {
        var claims = new java.util.concurrent.atomic.AtomicInteger();
        floorAt64();
        var start = new Location(world, .5, 65, .5); var end = new Location(world, 1.5, 65, .5);
        doReturn(start).when(player).getLocation();
        flight = new FlightService(host, (uuid, at) -> { claims.incrementAndGet(); return true; },
                time::get, GroundProbe::isSupported, 1, 15, true, slowFall);
        flight.start(player, 4_000); flush();
        for (int i = 0; i < 4; i++) advance(50);
        flush();
        int before = claims.get();
        clearInvocations(player);
        time.set(300_000_000); flight.move(new PlayerMoveEvent(player, start, end));
        doReturn(end).when(player).getLocation(); doReturn(1.5).when(player).getX();
        doReturn(new BoundingBox(1.2, 65, .2, 1.8, 66.8, .8)).when(player).getBoundingBox();
        advance(150); flush();
        verify(player, times(1)).wouldCollideUsing(any(BoundingBox.class));
        assertEquals(1, claims.get() - before);
        assertEquals(450, account().used()); assertEquals(3_550, flight.remaining(id));
    }

    @ParameterizedTest
    @ValueSource(strings = {"revoked", "native", "setterVeto"})
    void aFlightGrantLostDuringTakeoffRefundsOnlyThatReservation(String change) throws Exception {
        doAnswer(call -> {
            boolean granted = call.getArgument(0);
            allowFlight = granted && !change.equals("revoked");
            if (granted && change.equals("native")) doReturn(GameMode.CREATIVE).when(player).getGameMode();
            return null;
        }).when(player).setAllowFlight(anyBoolean());
        doAnswer(call -> {
            boolean requested = call.getArgument(0);
            if (requested && (change.equals("setterVeto") || !allowFlight)) {
                allowFlight = false;
                throw new IllegalArgumentException("Flight is disabled");
            }
            flying = requested;
            return null;
        }).when(player).setFlying(anyBoolean());
        flight.start(player, 5_000); flush();
        if (!change.equals("setterVeto")) verify(player, never()).setFlying(true);
        assertFalse(flight.busy(id)); assertFalse(flight.landings().tracks(player)); assertTrue(failures.isEmpty());
        assertEquals(change.equals("native"), allowFlight);
        assertEquals(60_000, account().available()); assertEquals(0, account().reserved()); assertEquals(0, account().used());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ADVENTURE", "CREATIVE", "SPECTATOR"})
    void aModeChangeAcceptedByALaterListenerSettlesAtTheEventTime(String name) throws Exception {
        var mode = GameMode.valueOf(name);
        flight.start(player, 4_000); flush();
        time.set(600_000_000);
        var event = new PlayerGameModeChangeEvent(player, mode, PlayerGameModeChangeEvent.Cause.COMMAND, null);
        event.setCancelled(true);
        var handler = FlightService.class.getMethod("gameMode", event.getClass()).getAnnotation(EventHandler.class);
        var listener = new org.bukkit.plugin.RegisteredListener(flight, (l, e) -> flight.gameMode(event),
                handler.priority(), mock(org.bukkit.plugin.Plugin.class), handler.ignoreCancelled());
        listener.callEvent(event);
        event.setCancelled(false);
        doReturn(mode).when(player).getGameMode();
        advance(400); flush();
        assertFalse(flight.busy(id));
        assertEquals(mode != GameMode.ADVENTURE, allowFlight);
        assertEquals(600, account().used()); assertEquals(59_400, account().available()); assertEquals(0, account().reserved());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void suspendingALandingCannotSaveAnAllowanceThatWasReplacedOrCleared(boolean replace) {
        var current = new java.util.concurrent.atomic.AtomicReference<FallProtection>();
        var effect = mock(FallProtection.SlowFall.class);
        var protection = new FallProtection(time::get, p -> {
            if (replace) current.get().grantOnArrival(p);
            else current.get().clear(p);
            return false;
        }, uuid -> player, 15, effect);
        current.set(protection);
        protection.grantOnArrival(player);
        time.set(3_000_000_000L);
        protection.suspend(player);
        assertFalse(playerData.containsKey(NamespacedKey.fromString("flycredit:fall_remaining_ns")));
        verify(effect, never()).apply(any(), anyInt());
        assertEquals(replace, protection.tracks(player));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void restoringALandingCannotReplaceANewerDecisionAboutThatPlayer(boolean replace) {
        var current = new java.util.concurrent.atomic.AtomicReference<FallProtection>();
        var once = new java.util.concurrent.atomic.AtomicBoolean();
        var protection = new FallProtection(time::get, p -> {
            if (once.compareAndSet(false, true)) {
                if (replace) current.get().grantOnArrival(p);
                else current.get().clear(p);
            }
            return false;
        }, uuid -> player, 15, slowFall);
        current.set(protection);
        playerData.put(NamespacedKey.fromString("flycredit:fall_remaining_ns"), 2_000_000_000L);
        protection.resume(player);
        assertEquals(replace, protection.tracks(player));
        time.set(3_000_000_000L);
        var damage = impact(protection);
        verify(damage, times(replace ? 1 : 0)).setCancelled(true);
        verify(impact(protection), never()).setCancelled(true);
    }

    @Test void leavingAnOldLandingSurfaceCannotConsumeANewerAllowance() {
        floorAt64();
        var protection = new FallProtection(time::get, p -> false, uuid -> player, 15, slowFall);
        var floor = new BoundingBox(0, 63, 0, 1, 64, 1);
        var once = new java.util.concurrent.atomic.AtomicBoolean();
        doAnswer(call -> {
            if (once.compareAndSet(false, true)) protection.grantOnArrival(player);
            return floor.overlaps(call.getArgument(0, BoundingBox.class));
        }).when(player).wouldCollideUsing(any());
        protection.grantOnArrival(player);
        protection.leaving(player, new Location(world, .5, 64, .5));
        verify(impact(protection)).setCancelled(true);
        verify(impact(protection), never()).setCancelled(true);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"death,false","death,true","revived,false","revived,true","quit,false","quit,true"})
    void aFinalMovementAndTheLaterLifecycleEventKeepTheirOwnTimes(String boundary, boolean onFloor) throws Exception {
        floorAt64();
        var from = new Location(world, .5, 65, .5);
        var to = new Location(world, .5, onFloor ? 64 : 65, 1.5);
        when(player.getLocation()).thenReturn(from);
        var floor = new BoundingBox(0, 63, 0, 3, 64, 3);
        doAnswer(c -> floor.overlaps(c.getArgument(0, BoundingBox.class))).when(player).wouldCollideUsing(any());
        flight = new FlightService(host, (uuid, at) -> true, time::get, GroundProbe::isSupported, 1, 15, true, slowFall);
        flight.start(player, 4_000); flush();
        time.set(300_000_000L);
        flight.move(new PlayerMoveEvent(player, from, to));
        doReturn(to).when(player).getLocation();
        doReturn(to.getY()).when(player).getY();
        doReturn(1.5).when(player).getZ();
        doReturn(new BoundingBox(.2, to.getY(), 1.2, .8, to.getY() + 1.8, 1.8)).when(player).getBoundingBox();
        time.set(700_000_000L);
        if (boundary.equals("quit")) {
            online = false;
            flight.quit(new PlayerQuitEvent(player, net.kyori.adventure.text.Component.empty(), PlayerQuitEvent.QuitReason.DISCONNECTED));
        } else {
            var death = mock(PlayerDeathEvent.class);
            when(death.getEntity()).thenReturn(player);
            when(player.isDead()).thenReturn(true);
            flight.death(death);
            if (boundary.equals("revived")) {
                when(death.isCancelled()).thenReturn(true);
                when(player.isDead()).thenReturn(false);
            }
        }
        advance(200); flush();
        if (boundary.equals("revived")) {
            assertTrue(flight.active(id));
            assertEquals(onFloor ? 3_700 : 3_100, flight.remaining(id));
            flight.stopManually(player); flush();
        }
        long expected = onFloor ? 300 : boundary.equals("revived") ? 900 : 700;
        assertEquals(expected, account().used());
        assertEquals(60_000 - expected, account().available());
        assertEquals(0, account().reserved());
        assertTrue(failures.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void finishingADeadPlayersRequestDropsLaterQueuedMovement(boolean active) throws Exception {
        var start = new Location(world, .5, 65, .5);
        when(player.getLocation()).thenReturn(start);
        flight.start(player, 4_000);
        if (active) flush();
        time.set(400_000_000L);
        var death = mock(PlayerDeathEvent.class);
        when(death.getEntity()).thenReturn(player); flight.death(death);
        time.set(450_000_000L);
        flight.move(new PlayerMoveEvent(player, start, start.clone().add(1, 0, 0)));
        when(player.isDead()).thenReturn(true);
        flight.quit(new PlayerQuitEvent(player, net.kyori.adventure.text.Component.empty(), PlayerQuitEvent.QuitReason.DISCONNECTED));
        flush(); advance(50);
        var damage = mock(EntityDamageEvent.class);
        when(damage.getCause()).thenReturn(EntityDamageEvent.DamageCause.FALL);
        when(damage.getEntity()).thenReturn(player);
        clearInvocations(player);
        flight.beforeFall(damage);
        verify(player, never()).getLocation();
        assertEquals(active ? 400 : 0, account().used());
        assertEquals(0, account().reserved());
    }

    @Test void aRetiredCheckpointCannotStopANewFlightService() throws Exception {
        var wrapped = mock(FlightService.Host.class, org.mockito.AdditionalAnswers.delegatesTo(host));
        flight = new FlightService(wrapped, (uuid, at) -> true, time::get, p -> false, 1, 15, false, slowFall);
        flight.start(player, 4_000); flush();
        var oldWrite = new java.util.concurrent.CompletableFuture<Void>();
        var delayedWriter = mock(DatabaseWorker.class, withSettings().mockMaker(org.mockito.MockMakers.INLINE));
        doReturn(oldWrite).when(delayedWriter).critical(any());
        doReturn(delayedWriter).when(wrapped).database();
        advance(100);
        verify(delayedWriter).critical(any());
        flight.stopAll(true); flush();
        flight = new FlightService(host, (uuid, at) -> true, time::get, p -> false, 20, 15, false, slowFall);
        flight.start(player, 2_000); flush();
        oldWrite.completeExceptionally(new java.sql.SQLException("old checkpoint"));
        flush();
        assertTrue(failures.isEmpty());
        assertTrue(flight.active(id));
        assertEquals(2_000, account().reserved());
        flight.stopManually(player); flush();
        assertEquals(59_900, account().available());
        assertEquals(100, account().used());
    }

    @ParameterizedTest
    @ValueSource(strings = {"movement", "death", "repeated"})
    void aPlayersFailedFinalEventCannotChangeAnotherPlayersShutdownRefund(String failure) throws Exception {
        var other = mock(Player.class);
        var otherId = UUID.randomUUID();
        var otherGrant = new java.util.concurrent.atomic.AtomicBoolean();
        var location = new Location(world, .5, 70, .5);
        when(other.getUniqueId()).thenReturn(otherId);
        when(other.getGameMode()).thenReturn(GameMode.SURVIVAL);
        when(other.isOnline()).thenReturn(true);
        when(other.hasPermission("flycredit.use")).thenReturn(true);
        when(other.getLocation()).thenReturn(location);
        when(other.getPersistentDataContainer()).thenReturn(mock(PersistentDataContainer.class));
        when(other.getAllowFlight()).thenAnswer(c -> otherGrant.get());
        doAnswer(c -> { otherGrant.set(c.getArgument(0)); return null; }).when(other).setAllowFlight(anyBoolean());
        var server = mock(FlightService.Host.class, org.mockito.AdditionalAnswers.delegatesTo(host));
        doReturn(other).when(server).onlinePlayer(otherId);
        var fault = new java.util.concurrent.atomic.AtomicBoolean();
        var unavailable = new IllegalStateException("claim unavailable");
        flight = new FlightService(server, (uuid, at) -> {
            if (fault.get() && id.equals(uuid)) throw unavailable;
            return true;
        }, time::get, p -> false, 20, 15, false, slowFall);
        database.critical(s -> s.addCredit(otherId, 5_000, "test")).join();
        flight.start(player, 4_000); flight.start(other, 4_000); flush();
        time.set(200_000_000L);
        flight.gameMode(new PlayerGameModeChangeEvent(other, GameMode.CREATIVE, PlayerGameModeChangeEvent.Cause.COMMAND, null));
        doReturn(GameMode.CREATIVE).when(other).getGameMode();
        time.set(400_000_000L);
        if (!failure.equals("death")) {
            if (failure.equals("repeated")) doThrow(unavailable).when(player).setFlying(false);
            var end = location.clone().add(2, 0, 0);
            flight.move(new PlayerMoveEvent(player, location, end));
            doReturn(end).when(player).getLocation(); fault.set(true);
        } else {
            var death = mock(PlayerDeathEvent.class);
            when(death.getEntity()).thenReturn(player);
            flight.death(death); doThrow(new IllegalStateException("provider unloaded")).when(death).isCancelled();
        }
        time.set(1_000_000_000L); flight.stopAll(true); flush();
        var row = database.critical(s -> s.account(otherId)).join();
        assertEquals(200, row.used());
        assertEquals(4_800, row.available());
        assertEquals(0, row.reserved());
        assertTrue(otherGrant.get());
        assertEquals(1, failures.size());
        assertEquals(0, account().reserved());
    }

    @Test void shutdownSettlesFromItsCapturedAccountIdAfterThePlayerHandleIsGone() throws Exception {
        flight.start(player, 4_000); flush();
        time.set(600_000_000L);
        doThrow(new IllegalStateException("player detached")).when(player).getUniqueId();
        try { flight.stopAll(true); }
        finally { doReturn(id).when(player).getUniqueId(); }
        flush();
        assertEquals(600, account().used());
        assertEquals(59_400, account().available());
        assertEquals(0, account().reserved());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void aCancelledMoveUsesTheAppliedReturnPointForInfoBeforeTheNextTick(boolean startsOnFloor, boolean teleport) throws Exception {
        Location start = new Location(world, .5, startsOnFloor ? 64 : 65, .5);
        Location returned = new Location(world, .5, startsOnFloor ? 65 : 64, .5);
        floorAt64();
        doReturn(start).when(player).getLocation();
        grounded = startsOnFloor;
        flight = new FlightService(host, (uuid, at) -> true, time::get, p -> grounded, 1, 15, true, slowFall);
        flight.start(player, 5_000); flush();
        time.set(400_000_000L);
        Location proposed = start.clone().add(.2, .25, 0);
        PlayerMoveEvent move = teleport
                ? new org.bukkit.event.player.PlayerTeleportEvent(player, start, proposed)
                : new PlayerMoveEvent(player, start, proposed);
        if (move instanceof org.bukkit.event.player.PlayerTeleportEvent change) flight.teleport(change);
        else flight.move(move);
        move.setCancelled(true);
        move.setFrom(returned);
        time.set(1_400_000_000L);
        // The amended return point has not been applied during dispatch.
        assertEquals(startsOnFloor ? 5_000 : 3_600, flight.remaining(id));
        doReturn(returned).when(player).getLocation();
        grounded = !startsOnFloor;
        long used = startsOnFloor ? 1_000 : 400;
        assertEquals(5_000 - used, flight.remaining(id));
        var snapshot = flight.usageSnapshot(id);
        assertEquals(snapshot, flight.usageSnapshots().get(id));
        assertEquals(used, database.critical(s -> s.flightStats(id, snapshot)).join().used());
        assertEquals(0, account().used());
        flight.tick(); flush();
        assertEquals(used, account().used());
        assertEquals(5_000 - used, account().reserved());
        assertEquals((startsOnFloor ? "Flight" : "Paused") + "  •  " + Amounts.clock(5_000 - used), latestBarTitle());
        flight.stopManually(player); flush();
        assertEquals(60_000 - used, account().available());
        assertEquals(0, account().reserved());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"tick,true", "tick,false", "manual,true", "manual,false", "nextMove,true", "nextMove,false"})
    void editingBothEndsOfAMoveKeepsTheOriginalClaimBoundary(String boundary, boolean replaceFrom) throws Exception {
        var inside = new Location(world, .5, 65, .5);
        var outside = new Location(world, 17.5, 65, .5);
        floorAt64();
        doReturn(inside.clone()).when(player).getLocation();
        flight = new FlightService(host, (uuid, loc) -> loc.getX() < 8, time::get, p -> false, 1, 15, false, slowFall);
        flight.start(player, 5_000); flush();
        time.set(300_000_000L);
        var move = new PlayerMoveEvent(player, inside.clone(), inside.clone().add(.1, 0, 0));
        flight.move(move);
        if (replaceFrom) move.setFrom(outside.clone());
        else move.getFrom().setX(outside.getX());
        move.setTo(outside.clone());
        doReturn(outside).when(player).getLocation();
        time.set(850_000_000L);
        switch (boundary) {
            case "tick" -> flight.tick();
            case "manual" -> flight.stopManually(player);
            case "nextMove" -> flight.move(new PlayerMoveEvent(player, outside, outside.clone().add(.1, 0, 0)));
            default -> throw new AssertionError(boundary);
        }
        flush();
        assertFalse(flight.busy(id));
        assertEquals(300, account().used());
        assertEquals(59_700, account().available());
        assertEquals(0, account().reserved());
        assertTrue(failures.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(longs = {250, 1000, 1150})
    void savingLandingProtectionCountsTimeSpentCheckingTheSurface(long checkMillis) {
        var protection = new FallProtection(time::get, p -> {
            time.addAndGet(checkMillis * 1_000_000L); return false;
        }, uuid -> player, 1, slowFall);
        protection.grantOnArrival(player);
        protection.suspend(player);
        long left = Math.max(0, 1000 - checkMillis);
        assertEquals(left * 1_000_000L, playerData.getOrDefault(NamespacedKey.fromString("flycredit:fall_remaining_ns"), 0L));
        assertEquals(Math.ceilDiv(left, 50), slowTicks);
        assertFalse(protection.tracks(player));
    }

    @ParameterizedTest
    @ValueSource(longs = {250, 1000, 1150})
    void restoringLandingProtectionCountsTimeOnlineDuringTheSurfaceCheck(long checkMillis) {
        var key = NamespacedKey.fromString("flycredit:fall_remaining_ns");
        playerData.put(key, 1_000_000_000L);
        var protection = new FallProtection(time::get, p -> {
            time.addAndGet(checkMillis * 1_000_000L); return false;
        }, uuid -> player, 15, slowFall);
        time.set(Long.MAX_VALUE - 500_000_000L);
        long entry = time.get();
        protection.resume(player);
        assertEquals(checkMillis < 1000, protection.tracks(player));
        if (checkMillis < 1000) time.set(entry + 1_000_000_000L);
        verify(impact(protection), never()).setCancelled(true);
        assertFalse(playerData.containsKey(key));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"claim,true", "claim,false", "permission,true", "permission,false"})
    void statsAtAnIneligibleArrivalStopAtTheSameInstantAsTheRefund(String denial, boolean cancelled) throws Exception {
        var inside = new Location(world, .5, 65, .5);
        var outside = new Location(world, 9.5, 65, .5);
        doReturn(inside).when(player).getLocation(); floorAt64();
        flight = new FlightService(host, (uuid, at) -> !denial.equals("claim") || at.getX() < 8,
                time::get, p -> false, 1, 15, true, slowFall);
        flight.start(player, 5_000); flush();
        time.set(300_000_000L);
        var event = new org.bukkit.event.player.PlayerTeleportEvent(player, inside, outside);
        flight.teleport(event);
        if (cancelled) { event.setCancelled(true); event.setFrom(outside.clone()); }
        doReturn(outside).when(player).getLocation();
        if (denial.equals("permission")) doReturn(false).when(player).hasPermission("flycredit.use");
        time.set(1_800_000_000L);
        var projected = flight.usageSnapshot(id);
        assertEquals(projected, flight.usageSnapshots().get(id));
        assertEquals(300, database.critical(s -> s.flightStats(id, projected)).join().used());
        assertEquals(5_000, account().reserved()); // Reading stats cannot close a reservation.
        flight.tick(); flush();
        assertEquals(300, account().used()); assertEquals(59_700, account().available());
        assertEquals(0, account().reserved()); assertFalse(allowFlight);
    }

    @Test void queryingTheMeterFromInsideTheClaimProviderCannotStartAnotherClaimQuery() throws Exception {
        var inside = new Location(world, .5, 65, .5);
        var next = new Location(world, 1.5, 65, .5);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        doReturn(inside).when(player).getLocation(); floorAt64();
        flight = new FlightService(host, (uuid, at) -> {
            if (at.getBlockX() == 1) {
                assertEquals(1, calls.incrementAndGet());
                assertEquals(4_700, flight.remaining(uuid));
            }
            return true;
        }, time::get, p -> false, 1, 15, true, slowFall);
        flight.start(player, 5_000); flush();
        time.set(300_000_000L);
        flight.move(new PlayerMoveEvent(player, inside, next));
        doReturn(next).when(player).getLocation(); time.set(800_000_000L);
        assertEquals(4_200, flight.remaining(id));
        assertEquals(1, calls.get());
        // Finish in the original permitted block without requesting another lookup at x=1.
        doReturn(inside).when(player).getLocation(); flight.stopManually(player); flush();
        assertEquals(800, account().used());
    }

    @ParameterizedTest
    @ValueSource(longs = {318, 2053, 7749, 10007})
    void aSequenceOfPhysicalMovementsMatchesAnIndependentAirTimeLedger(long seed) throws Exception {
        var position = new java.util.concurrent.atomic.AtomicReference<>(new Location(world, .5, 64, .5));
        var floor = new BoundingBox(0, 63, 0, 4, 64, 4);
        when(player.getWorld()).thenReturn(world);
        when(player.getLocation()).thenAnswer(i -> position.get().clone());
        when(player.getX()).thenAnswer(i -> position.get().getX());
        when(player.getY()).thenAnswer(i -> position.get().getY());
        when(player.getZ()).thenAnswer(i -> position.get().getZ());
        when(world.isChunkLoaded(0, 0)).thenReturn(true);
        when(player.getBoundingBox()).thenAnswer(i -> {
            Location p = position.get();
            return new BoundingBox(p.getX()-.3, p.getY(), .2, p.getX()+.3, p.getY()+1.8, .8);
        });
        when(player.wouldCollideUsing(any())).thenAnswer(i -> floor.overlaps(i.getArgument(0, BoundingBox.class)));
        flight = new FlightService(host, (uuid, at) -> true, time::get, GroundProbe::isSupported, 1, 15, true, slowFall);
        flight.start(player, 40_000); flush();
        var random = new Random(seed);
        long usedNanos = 0;
        for (int i = 0; i < 100; i++) {
            long elapsed = 1 + random.nextInt(85_000_000);
            Location from = position.get();
            if (from.getY() > 64) usedNanos += elapsed;
            time.addAndGet(elapsed);
            double x = i % 2 == 0 ? .65 : .55;
            var to = new Location(world, x, 64 + random.nextInt(3) * .25, .5);
            var move = new org.bukkit.event.player.PlayerTeleportEvent(player, from.clone(), to);
            flight.teleport(move);
            Location applied = to;
            switch (random.nextInt(4)) {
                case 1 -> { move.setCancelled(true); applied = from; }
                case 2 -> { applied = new Location(world, .75, 64 + random.nextInt(2), .5); move.setTo(applied); }
                case 3 -> { applied = new Location(world, .8, 64 + random.nextInt(2), .5); move.setFrom(applied); move.setCancelled(true); }
            }
            position.set(applied);
            if (random.nextBoolean()) toggleFlight(!flying);
            long dwell = 1 + random.nextInt(13_000_000);
            if (applied.getY() > 64) usedNanos += dwell;
            time.addAndGet(dwell);
            long left = 40_000 - usedNanos / 1_000_000L;
            assertEquals(left, flight.remaining(id), "movement " + i);
            if (i % 4 == 0) {
                flight.tick(); flush();
                assertEquals(40_000 - left, account().used());
                assertEquals(left, account().reserved());
                assertEquals((applied.getY() == 64 ? "Paused" : "Flight") + "  •  " + Amounts.clock(left), latestBarTitle());
            }
        }
        flight.stopManually(player); flush();
        assertEquals(usedNanos / 1_000_000L, account().used());
        assertEquals(60_000 - account().used(), account().available());
        assertEquals(0, account().reserved()); assertTrue(failures.isEmpty());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"manual,CREATIVE", "manual,SPECTATOR", "automatic,CREATIVE", "automatic,SPECTATOR"})
    void revokingSurvivalFlightCannotDisableANativeModeEnteredDuringTheAbilityUpdate(String ending, GameMode mode) throws Exception {
        flight.start(player, 5_000); flush();
        time.set(600_000_000L);
        clearInvocations(player);
        doAnswer(call -> {
            flying = call.getArgument(0);
            if (!flying) {
                doReturn(mode).when(player).getGameMode();
                allowFlight = true;
            }
            return null;
        }).when(player).setFlying(anyBoolean());
        if (ending.equals("manual")) flight.stopManually(player);
        else flight.stop(player, "flight.accessLost");
        flush();
        assertTrue(allowFlight);
        verify(player, never()).setAllowFlight(false);
        verify(player, never()).setFallDistance(0);
        assertFalse(flight.busy(id)); assertFalse(flight.landings().tracks(player));
        assertTrue(playerData.isEmpty());
        assertEquals(600, account().used()); assertEquals(59_400, account().available());
    }

    @Test void restoringAPlayerDuringRevocationCannotRevokeTheSameGrantTwice() throws Exception {
        flight.start(player, 5_000); flush();
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        clearInvocations(player);
        doAnswer(call -> {
            flying = call.getArgument(0);
            if (!flying && calls.incrementAndGet() == 1) flight.restorePlayer(player);
            return null;
        }).when(player).setFlying(anyBoolean());
        time.set(600_000_000L);
        flight.stopManually(player); flush();
        assertEquals(1, calls.get());
        verify(player, times(1)).setAllowFlight(false);
        verify(player, never()).setFallDistance(0);
        assertFalse(flight.landings().tracks(player));
        assertEquals(59_400, account().available());
        assertEquals(600, account().used()); assertEquals(0, account().reserved());
    }

    @ParameterizedTest
    @ValueSource(strings = {"it-IT", "en-GB", "de-DE"})
    void infoShowsActualUsageInTheClientsLanguageBetweenARollbackAndItsNextTick(String locale) throws Exception {
        boolean italian = locale.startsWith("it");
        when(player.locale()).thenReturn(Locale.forLanguageTag(locale));
        var air = new Location(world, .5, 65, .5);
        var floor = new Location(world, .5, 64, .5);
        floorAt64(); doReturn(air).when(player).getLocation();
        flight = new FlightService(host, (uuid, at) -> true, time::get, p -> grounded, 1, 15, true, slowFall);
        flight.start(player, 10_000); flush();
        time.set(2_250_000_000L);
        var move = new PlayerMoveEvent(player, air, air.clone().add(.1, 0, 0));
        flight.move(move); move.setCancelled(true); move.setFrom(floor);
        doReturn(floor).when(player).getLocation(); grounded = true;
        time.set(5_100_000_000L);
        List<String> expected = List.of(italian ? "FlyCredit » Il tuo credito di volo" : "FlyCredit » Your flight credit",
                italian ? "Credito disponibile  ·  50s" : "Available credit  ·  50s",
                italian ? "Tempo totale di volo utilizzato  ·  2s" : "Total flight time used  ·  2s");
        assertEquals(expected, ownInfoLines());
        flight.tick(); flush();
        assertEquals(expected, ownInfoLines());
        assertEquals(2_250, account().used()); assertEquals(7_750, account().reserved());
        assertEquals((italian ? "In pausa" : "Paused") + "  •  00:08", latestBarTitle());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void retryingAnAbilityResetRemembersWhetherThePlayerStoppedVoluntarily(boolean manual, boolean reload) throws Exception {
        flight.start(player, 5_000); flush();
        var first = new java.util.concurrent.atomic.AtomicBoolean(true);
        doAnswer(call -> {
            if (first.getAndSet(false)) throw new IllegalStateException("Player abilities temporarily unavailable");
            allowFlight = call.getArgument(0);
            return null;
        }).when(player).setAllowFlight(anyBoolean());
        time.set(1_000_000_000L);
        assertThrows(IllegalStateException.class, () -> {
            if (manual) flight.stopManually(player);
            else flight.stop(player, null);
        });
        flush();
        assertTrue(allowFlight); assertFalse(flight.busy(id));
        if (reload) {
            flight.stopAll(true);
            flight = new FlightService(host, (uuid, at) -> true, time::get, p -> false, 1, 15, false, slowFall);
        }
        clearInvocations(player);
        flight.restorePlayer(player);
        assertFalse(allowFlight); assertEquals(1_000, account().used()); assertEquals(59_000, account().available());
        verify(player, times(manual ? 0 : 1)).setFallDistance(0);
        verify(impact(flight.landings()), times(manual ? 0 : 1)).setCancelled(true);
        verify(impact(flight.landings()), never()).setCancelled(true);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "world,tick", "world,quit", "world,shutdown", "moves,tick", "moves,manual", "moves,respawn",
            "mode,info", "mode,all", "mode,active", "outside,tick"})
    void laterEventsCannotChargePastAnEarlierDeath(String later, String boundary) throws Exception {
        floorAt64();
        var inside = new Location(world, .5, 65, .5);
        when(player.getLocation()).thenReturn(inside);
        flight = new FlightService(host, (uuid, loc) -> loc.getX() < 8, time::get, p -> false, 1, 15, false, slowFall);
        flight.start(player, 6_000); flush();
        time.set(375_500_000L);
        var death = mock(PlayerDeathEvent.class);
        when(death.getEntity()).thenReturn(player);
        flight.death(death);
        when(player.isDead()).thenReturn(true);
        time.set(1_125_000_000L);
        switch (later) {
            case "world", "outside" -> {
                if (later.equals("outside")) doReturn(new Location(world, 10.5, 65, .5)).when(player).getLocation();
                flight.world(new org.bukkit.event.player.PlayerChangedWorldEvent(player, world));
            }
            case "moves" -> {
                var next = new Location(world, 1.5, 65, .5);
                flight.move(new PlayerMoveEvent(player, inside, next));
                doReturn(next).when(player).getLocation();
                time.addAndGet(125_000_000L);
                flight.move(new PlayerMoveEvent(player, next, next.clone().add(.1, 0, 0)));
            }
            case "mode" -> {
                var changed = new PlayerGameModeChangeEvent(player, GameMode.SPECTATOR);
                flight.gameMode(changed);
                doReturn(GameMode.SPECTATOR).when(player).getGameMode();
            }
            default -> throw new AssertionError(later);
        }
        time.set(2_000_000_000L);
        switch (boundary) {
            case "tick" -> flight.tick();
            case "quit" -> flight.quit(new PlayerQuitEvent(player, net.kyori.adventure.text.Component.empty(), PlayerQuitEvent.QuitReason.DISCONNECTED));
            case "manual" -> flight.stopManually(player);
            case "info" -> { var sample = flight.usageSnapshot(id); assertEquals(375, database.critical(s -> s.flightStats(id, sample)).join().used()); flight.tick(); }
            case "all" -> { var sample = flight.usageSnapshots().get(id); assertEquals(375, database.critical(s -> s.flightStats(id, sample)).join().used()); flight.tick(); }
            case "active" -> { flight.active(id); flight.tick(); }
            case "shutdown" -> flight.stopAll(true);
            case "respawn" -> {
                doReturn(false).when(player).isDead();
                flight.respawn(new org.bukkit.event.player.PlayerRespawnEvent(player, inside, false, false, false, org.bukkit.event.player.PlayerRespawnEvent.RespawnReason.DEATH));
            }
            default -> throw new AssertionError(boundary);
        }
        flush();
        assertEquals(375, account().used()); assertEquals(59_625, account().available());
        assertEquals(0, account().reserved()); assertFalse(flight.busy(id)); assertFalse(flight.landings().tracks(player));
        assertTrue(failures.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRevivedPlayerIsChargedForTheActualIntervalAfterAnInterveningLanding(boolean cancelledLate) throws Exception {
        floorAt64();
        var air = new Location(world, .5, 65, .5); var floor = new Location(world, .5, 64, .5);
        doReturn(air).when(player).getLocation();
        flight = new FlightService(host, (uuid, at) -> true, time::get, p -> grounded, 1, 15, true, slowFall);
        flight.start(player, 5_000); flush();
        time.set(300_000_000L);
        var death = mock(PlayerDeathEvent.class); when(death.getEntity()).thenReturn(player);
        when(death.isCancelled()).thenReturn(!cancelledLate);
        flight.death(death);
        time.set(800_000_000L);
        flight.teleport(new org.bukkit.event.player.PlayerTeleportEvent(player, air, floor));
        doReturn(floor).when(player).getLocation(); grounded = true;
        if (cancelledLate) when(death.isCancelled()).thenReturn(true);
        time.set(1_500_000_000L);
        flight.tick(); flush();
        assertTrue(flight.active(id)); assertEquals(800, account().used());
        assertEquals(4_200, account().reserved()); assertEquals("Paused  •  00:05", latestBarTitle());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "world,tick", "moves,tick", "world,info", "moves,shutdown", "world,death", "moves,quit",
            "world,revived", "moves,veto", "world,earlierDeathVeto"})
    void aModeDecisionKeepsItsOwnMeterReadingAcrossOtherEvents(String later, String boundary) throws Exception {
        floorAt64();
        var air = new Location(world, .5, 65, .5);
        doReturn(air).when(player).getLocation();
        flight = new FlightService(host, (uuid, loc) -> true, time::get, p -> false, 1, 15, false, slowFall);
        flight.start(player, 6_000); flush();
        var death = mock(PlayerDeathEvent.class);
        when(death.getEntity()).thenReturn(player);
        if (boundary.equals("earlierDeathVeto")) {
            time.set(100_000_000L);
            flight.death(death);
        }
        time.set(375_500_000L);
        var mode = new PlayerGameModeChangeEvent(player, GameMode.CREATIVE, PlayerGameModeChangeEvent.Cause.COMMAND, null);
        flight.gameMode(mode);
        time.set(1_125_000_000L);
        if (later.equals("world")) flight.world(new org.bukkit.event.player.PlayerChangedWorldEvent(player, world));
        else {
            var next = new Location(world, .7, 65, .5);
            flight.move(new PlayerMoveEvent(player, air, next)); doReturn(next).when(player).getLocation();
            time.addAndGet(50_000_000L);
            flight.move(new PlayerMoveEvent(player, next, next.clone().add(.1, 0, 0)));
        }
        if (boundary.equals("death") || boundary.equals("revived")) {
            time.set(1_250_000_000L);
            flight.death(death);
            when(player.isDead()).thenReturn(boundary.equals("death"));
        }
        if (boundary.equals("veto")) mode.setCancelled(true);
        else doReturn(GameMode.CREATIVE).when(player).getGameMode();
        if (boundary.equals("revived") || boundary.equals("earlierDeathVeto")) when(death.isCancelled()).thenReturn(true);
        time.set(2_000_000_000L);
        switch (boundary) {
            case "info" -> {
                var sample = flight.usageSnapshot(id);
                assertEquals(375, database.critical(s2 -> s2.flightStats(id, sample)).join().used());
            }
            case "quit" -> flight.quit(new PlayerQuitEvent(player, net.kyori.adventure.text.Component.empty(),
                    PlayerQuitEvent.QuitReason.DISCONNECTED));
            case "shutdown" -> flight.stopAll(true);
            default -> flight.tick();
        }
        flush();
        if (boundary.equals("veto")) {
            assertTrue(flight.active(id)); flight.stopManually(player); flush();
        }
        int expected = boundary.equals("veto") ? 2_000 : 375;
        assertEquals(expected, account().used());
        assertEquals(60_000 - expected, account().available()); assertEquals(0, account().reserved());
        assertFalse(flight.busy(id)); assertFalse(flight.landings().tracks(player)); assertTrue(failures.isEmpty());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "lateCancel,clear", "lateCancel,tick", "lateNoOverride,clear", "lateAccept,tick",
            "lateOverride,clear", "twoVetoes,clear", "acceptedThenVeto,clear", "lateCancel,suspend",
            "lateCancel,shutdown", "lateAccept,shutdown", "unrelated,clear"})
    void cleanupUsesTheFinalPotionDecision(String scenario, String boundary) throws Exception {
        var potion = mock(FallProtection.SlowFall.class);
        var protection = new FallProtection(time::get, p -> false, uuid -> player, 15, potion);
        var owner = NamespacedKey.fromString("flycredit:fall_owns_effect");
        var limit = NamespacedKey.fromString("flycredit:fall_effect_ticks");
        protection.grantOnArrival(player);
        playerData.put(owner, (byte) 1);
        playerData.put(limit, 120);
        when(potion.concerns(any())).thenReturn(!scenario.equals("unrelated"));
        var handler = FallProtection.class.getMethod("effectChanged", EntityPotionEffectEvent.class).getAnnotation(EventHandler.class);
        var listener = new org.bukkit.plugin.RegisteredListener(protection,
                (l, event) -> protection.effectChanged((EntityPotionEffectEvent) event),
                handler.priority(), mock(org.bukkit.plugin.Plugin.class), handler.ignoreCancelled());
        var event = potionChange();
        if (scenario.equals("lateAccept")) event.setCancelled(true);
        if (scenario.equals("lateOverride")) event.setOverride(false);
        listener.callEvent(event);
        switch (scenario) {
            case "lateCancel", "twoVetoes" -> event.setCancelled(true);
            case "lateNoOverride" -> event.setOverride(false);
            case "lateAccept" -> event.setCancelled(false);
            case "lateOverride" -> event.setOverride(true);
            default -> { }
        }
        if (scenario.equals("twoVetoes") || scenario.equals("acceptedThenVeto")) {
            var other = potionChange();
            listener.callEvent(other);
            other.setCancelled(true);
        }
        boolean foreign = scenario.equals("lateAccept") || scenario.equals("lateOverride") || scenario.equals("acceptedThenVeto");
        switch (boundary) {
            case "tick" -> protection.tick(time.get());
            case "suspend" -> protection.suspend(player);
            case "shutdown" -> protection.suspendAll();
            default -> { }
        }
        if (!boundary.equals("clear")) assertEquals(!foreign, playerData.containsKey(owner));
        protection.clear(player);
        verify(potion, times(foreign ? 0 : 1)).remove(player, 120);
        assertFalse(playerData.containsKey(owner)); assertFalse(playerData.containsKey(limit));
    }

    private EntityPotionEffectEvent potionChange() {
        var previous = mock(org.bukkit.potion.PotionEffect.class, withSettings().mockMaker(MockMakers.INLINE));
        var next = mock(org.bukkit.potion.PotionEffect.class, withSettings().mockMaker(MockMakers.INLINE));
        return new EntityPotionEffectEvent(player, previous, next, null, EntityPotionEffectEvent.Cause.PLUGIN,
                EntityPotionEffectEvent.Action.CHANGED, true);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"death,false,4000","mode,false,4000","death,true,4000","mode,true,4000",
            "death,false,800","mode,false,800","death,true,800","mode,true,800"})
    void periodicSavingCannotPassAnEventThatArrivesInsideTheTick(String kind, boolean vetoed, int reserved) throws Exception {
        floorAt64();
        doReturn(new Location(world, .5, 65, .5)).when(player).getLocation();
        var armed = new java.util.concurrent.atomic.AtomicBoolean();
        var death = mock(PlayerDeathEvent.class);
        when(death.getEntity()).thenReturn(player);
        var mode = new PlayerGameModeChangeEvent(player, GameMode.CREATIVE, PlayerGameModeChangeEvent.Cause.COMMAND, null);
        flight = new FlightService(host, (uuid, loc) -> true, time::get, p -> {
            if (armed.getAndSet(false)) {
                time.set(375_500_000L);
                if (kind.equals("death")) flight.death(death); else flight.gameMode(mode);
                time.set(1_125_000_000L);
                flight.world(new org.bukkit.event.player.PlayerChangedWorldEvent(player, world));
                if (kind.equals("death")) {
                    when(death.isCancelled()).thenReturn(vetoed);
                    doReturn(!vetoed).when(player).isDead();
                } else {
                    mode.setCancelled(vetoed);
                    if (!vetoed) doReturn(GameMode.CREATIVE).when(player).getGameMode();
                }
            }
            return false;
        }, 1, 15, true, slowFall);
        flight.start(player, reserved); flush(); armed.set(true);
        time.set(250_000_000L); flight.tick(); flush();
        if (!vetoed) assertTrue(account().used() <= 375, "A pending decision limits the durable checkpoint");
        time.set(2_000_000_000L); flight.tick(); flush();
        if (vetoed) flight.stopManually(player);
        flush();
        assertEquals(vetoed ? Math.min(reserved, 2_000) : 375, account().used());
        assertEquals(60_000 - account().used(), account().available());
        assertEquals(0, account().reserved()); assertTrue(failures.isEmpty());
    }
}
