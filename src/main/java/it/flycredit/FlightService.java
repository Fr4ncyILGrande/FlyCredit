package it.flycredit;

import it.flycredit.core.*;
import it.flycredit.integration.ClaimAccess;
import org.bukkit.*;
import org.bukkit.boss.*;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.*;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.persistence.PersistentDataContainer;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.*;

/** Server-thread session ownership; the database worker only receives immutable values. */
public final class FlightService implements Listener {
    private static final NamespacedKey OWN_FLIGHT = NamespacedKey.fromString("flycredit:granted_flight");
    private enum Ending { AUTOMATIC, MOVING, MANUAL, NATIVE_MODE, RESTORED, DEATH, CANCELLED_TAKEOFF }
    interface Host {
        DatabaseWorker database();
        void onMain(Runnable task);
        <T> void persist(DatabaseWorker.Operation<T> operation);
        void message(CommandSender player, String key, Object... arguments);
        void report(CommandSender player, Throwable error);
        void failClosed(Throwable error);
        BossBar createFlightBar();
        Player onlinePlayer(UUID id);
        void dependencyLost();
    }
    private final Host host;
    private final BiPredicate<UUID, Location> claims;
    private final LongSupplier clock;
    private final Predicate<Player> grounded;
    private final Map<UUID, Session> sessions = new HashMap<>();
    private record Request(Player player, UUID token) {}
    private final Map<UUID, Request> pending = new HashMap<>();
    private final Set<Player> resettingFlight = Collections.newSetFromMap(new IdentityHashMap<>());
    private List<Session> tickOrder;
    private record Movement(PlayerMoveEvent event, UUID token, long at, World fromWorld, int fromX, int fromY, int fromZ) {
        Movement(PlayerMoveEvent event, UUID token, long at, Location from) {
            this(event, token, at, from.getWorld(), from.getBlockX(), from.getBlockY(), from.getBlockZ());
        }

        boolean checksClaim(Location actual) {
            return event instanceof PlayerTeleportEvent || event.isCancelled() || fromWorld != actual.getWorld()
                    || fromX != actual.getBlockX() || fromY != actual.getBlockY() || fromZ != actual.getBlockZ();
        }
    }
    private final Map<UUID, Movement> movements = new HashMap<>();
    private record DeathNotice(PlayerDeathEvent event, UUID token, long at, long remaining, ModeChange earlierMode) {
        boolean precedes(UUID otherToken, long boundary) {
            return Objects.equals(token, otherToken) && boundary - at >= 0 && !event.isCancelled();
        }
    }
    private final Map<Player, DeathNotice> deaths = new IdentityHashMap<>();
    private record ModeChange(PlayerGameModeChangeEvent event, UUID token, long remaining) {}
    private final Map<Player, ModeChange> modeChanges = new IdentityHashMap<>();
    private final FallProtection landings;
    private long ticks;
    private boolean closed;
    private final int checkpointTicks;
    private final boolean bars;
    private CompletableFuture<Void> saving;
    private long savingSince;
    private int nextValidationPhase;
    private record End(Session session, String messageKey) {}
    private record Notice(UUID player, String message) {}
    private static final class Session {
        final Player player;
        final UUID id;
        final UUID token;
        final FlightMeter meter;
        final long initial;
        BossBar bar;
        final int validationPhase;
        long submitted;
        long shownSecond = -1;
        boolean shownConsuming;
        boolean inspectingArrival;
        Language shownLanguage;
        Session(Player p, UUID token, long millis, long now, int validationPhase) {
            player = p; id = p.getUniqueId(); this.token = token;
            this.validationPhase = validationPhase;
            meter = new FlightMeter(millis, now); initial = millis; submitted = millis;
        }
    }
    public FlightService(FlyCreditPlugin plugin, ClaimAccess claims) {
        this(plugin, claims::canFly, System::nanoTime, GroundProbe::isSupported,
                boundedSetting(plugin.getConfig(), "storage.checkpoint-ticks", 20, 200),
                boundedSetting(plugin.getConfig(), "flight.fall-protection-seconds", 15, 60),
                plugin.getConfig().getBoolean("flight.bossbar", true), FallProtection.BUKKIT_EFFECT);
    }
    static int boundedSetting(org.bukkit.configuration.ConfigurationSection config, String path, int fallback, int maximum) {
        if (!(config.get(path) instanceof Number value)) return fallback;
        double number = value.doubleValue();
        if (!Double.isFinite(number) && !(value instanceof java.math.BigInteger)) return fallback;
        return (int) Math.clamp(number, 1.0, (double) maximum);
    }
    FlightService(Host host, BiPredicate<UUID, Location> claims, LongSupplier clock,
                  Predicate<Player> grounded, int checkpointTicks, int protectionSeconds, boolean bars,
                  FallProtection.SlowFall slowFall) {
        this.host = host; this.claims = claims; this.clock = clock; this.grounded = grounded;
        this.checkpointTicks = Math.max(1, Math.min(200, checkpointTicks));
        this.landings = new FallProtection(clock, grounded, host::onlinePlayer, protectionSeconds, slowFall);
        this.bars = bars;
    }
    FallProtection landings() { return landings; }
    private boolean survival(Player p) {
        GameMode mode = p.getGameMode();
        return mode == GameMode.SURVIVAL || mode == GameMode.ADVENTURE;
    }
    private boolean hasFlightAccess(Player p) {
        return survival(p) && p.hasPermission("flycredit.use");
    }
    private boolean canUse(Player p) {
        return p.isOnline() && !p.isDead() && hasFlightAccess(p);
    }
    private boolean allowedHere(Player p, Location at) {
        return at != null && claims.test(p.getUniqueId(), at);
    }
    private boolean valid(Player p, Location at) { return canUse(p) && allowedHere(p, at); }
    private Session currentSession(UUID id) {
        if (!modeChanges.isEmpty()) {
            Session previous = sessions.get(id);
            if (previous != null) applyConfirmedMode(previous.player);
            else {
                Request request = pending.get(id);
                if (request != null) applyConfirmedMode(request.player());
            }
        }
        return sessions.get(id);
    }
    public boolean active(UUID id) { return currentSession(id) != null; }
    public boolean busy(UUID id) { return active(id) || pending.containsKey(id); }
    public long remaining(UUID id) {
        Session session = currentSession(id);
        if (session == null) return 0;
        long left = displayedRemaining(session, clock.getAsLong());
        return sessions.get(id) == session ? left : 0;
    }
    private long displayedRemaining(Session session, long now) {
        DeathNotice death = deaths.get(session.player);
        if (death != null && session.token.equals(death.token()) && !death.event().isCancelled() && session.player.isDead())
            return death.remaining();
        Movement move = movements.get(session.id);
        if (move != null && move.token().equals(session.token) && now - move.at() > 0) {
            Location actual = session.player.getLocation();
            Location target = move.event().isCancelled() ? move.event().getFrom() : move.event().getTo();
            if (actual != null && target != null && actual.getWorld() == target.getWorld()
                    && actual.getX() == target.getX() && actual.getY() == target.getY() && actual.getZ() == target.getZ())
                return session.meter.projectedMillis(now, move.at(), consumesAtArrival(session, move, actual));
        }
        return session.meter.remainingMillisAt(now);
    }
    private boolean consumesAtArrival(Session session, Movement move, Location actual) {
        // A provider may inspect the account while answering our own query. Only time up to
        // the boundary is confirmed until its answer arrives. An inspection never settles credit.
        if (session.inspectingArrival) return false;
        session.inspectingArrival = true;
        try {
            return !grounded.test(session.player) && (!move.checksClaim(actual) || arrivalIssue(session.player, actual) == null);
        } finally { session.inspectingArrival = false; }
    }

    CreditStore.Checkpoint usageSnapshot(UUID player) {
        Session session = currentSession(player);
        if (session == null) return null;
        long remaining = displayedRemaining(session, clock.getAsLong());
        return sessions.get(player) == session ? new CreditStore.Checkpoint(player, session.token, remaining, false) : null;
    }
    Map<UUID, CreditStore.Checkpoint> usageSnapshots() {
        if (!modeChanges.isEmpty()) List.copyOf(modeChanges.keySet()).forEach(this::applyConfirmedMode);
        if (sessions.isEmpty()) return Map.of();
        long now = clock.getAsLong();
        var snapshots = new HashMap<UUID, CreditStore.Checkpoint>(sessions.size());
        Collection<Session> view = movements.isEmpty() ? sessions.values() : List.copyOf(sessions.values());
        for (Session s : view) {
            long remaining = displayedRemaining(s, now);
            if (sessions.get(s.id) == s) snapshots.put(s.id, new CreditStore.Checkpoint(s.id, s.token, remaining, false));
        }
        return snapshots;
    }
    private void requireOpen() {
        if (closed) throw new CreditException("error.busy");
    }
    public void start(Player p, long amount) {
        requireOpen();
        if (amount <= 0 || amount > Amounts.MAX_MILLIS) throw new CreditException("amount.invalid");
        if (busy(p.getUniqueId())) throw new CreditException("flight.busy");
        if (!p.hasPermission("flycredit.use")) throw new CreditException("command.permission");
        if (!survival(p)) throw new CreditException("flight.gameModeRequired");
        if (!p.isOnline() || p.isDead() || !allowedHere(p, p.getLocation())) throw new CreditException("flight.claimRequired");
        if (p.getAllowFlight()) throw new CreditException("flight.alreadyFlying");
        UUID id = p.getUniqueId(), token = UUID.randomUUID();
        Request request = new Request(p, token);
        // Permission and claim lookups can call back into the plugin before this reservation is queued.
        requireOpen();
        if (sessions.containsKey(id) || pending.putIfAbsent(id, request) != null) throw new CreditException("flight.busy");
        var reservation = host.database().submit(store -> store.reserve(id, token, amount));
        if (reservation.isCompletedExceptionally()) {
            pending.remove(id, request);
            reservation.whenComplete((unused, error) -> host.report(p, error));
            return;
        }
        reservation.whenComplete((reserved, error) ->
                host.onMain(() -> guarded(() -> activate(request, reserved, error))));
    }
    private void release(UUID id, UUID token, String message) {
        host.persist(store -> {
            store.releaseReservation(id, token);
            confirm(id, message);
            return null;
        });
    }
    private void confirm(UUID player, String message) {
        if (message != null) host.onMain(() -> notifyOnline(player, message));
    }
    private void notifyOnline(UUID id, String message) {
        Player connected = host.onlinePlayer(id);
        if (connected != null) host.message(connected, message);
    }
    private void activate(Request request, Long reserved, Throwable error) {
        Player p = request.player();
        UUID id = p.getUniqueId(), token = request.token();
        if (pending.get(id) == request) {
            resolveDeath(p);
            finishMovement(p);
            applyConfirmedMode(p);
        }
        boolean current = pending.get(id) == request;
        if (error != null) {
            pending.remove(id, request);
            if (current) host.report(p, error);
            else if (!(FlyCreditPlugin.causeOf(error) instanceof CreditException)) host.failClosed(error);
            return;
        }
        // Cancellation already queued a token-specific refund before a replacement request could start.
        if (!current) return;
        try {
            if (canTakeOff(p)) {
                if (pending.get(id) != request) return;
                // Removing our old potion can synchronously stop the request or grant flight elsewhere.
                boolean removedEffect = landings.clear(p);
                if (pending.get(id) != request) return;
                if (!removedEffect || canTakeOff(p)) {
                    enableFlight(request, reserved);
                    return;
                }
            }
            if (pending.remove(id, request)) {
                release(id, token, "flight.startCancelled");
            }
        } catch (RuntimeException | LinkageError ex) {
            if (pending.remove(id, request)) release(id, token, null);
            throw ex; // The guard stops every session if an integration or Bukkit call fails.
        }
    }
    private boolean canTakeOff(Player p) {
        Location checked = p.getLocation();
        if (!valid(p, checked)) return false;
        // The claim provider can teleport the player, replace the connection or revoke permission.
        Location current = p.getLocation();
        return current != null && sameBlock(current, checked) && canUse(p)
                && host.onlinePlayer(p.getUniqueId()) == p && !p.getAllowFlight();
    }
    private void enableFlight(Request request, long reserved) {
        Player p = request.player();
        UUID id = p.getUniqueId();
        Session s = new Session(p, request.token(), reserved, clock.getAsLong(), nextValidationPhase);
        if (!pending.remove(id, request)) return;
        nextValidationPhase = (nextValidationPhase + 1) % 5;
        sessions.put(id, s);
        tickOrder = null;
        p.getPersistentDataContainer().set(OWN_FLIGHT, PersistentDataType.BYTE, (byte) 1);
        p.setAllowFlight(true);
        if (endRejectedGrant(s)) return;
        try { p.setFlying(true); }
        catch (IllegalArgumentException ex) {
            if (!endRejectedGrant(s)) throw ex;
            return;
        }
        if (sessions.get(id) != s) return;
        boolean supported = grounded.test(p);
        if (sessions.get(id) != s) return;
        s.meter.update(clock.getAsLong(), !supported);
        if (bars) attachBar(s);
        if (sessions.get(id) == s) host.message(p, "flight.started", Amounts.format(reserved));
    }
    private boolean endRejectedGrant(Session session) {
        if (sessions.get(session.id) != session) return true;
        Player player = session.player;
        boolean accepted = player.getAllowFlight() && canUse(player) && host.onlinePlayer(session.id) == player;
        if (sessions.get(session.id) != session) return true;
        if (!accepted) stop(player, "flight.startCancelled", Ending.CANCELLED_TAKEOFF);
        return !accepted;
    }
    public void stop(Player p, String reasonKey) {
        if (!deaths.isEmpty() && p.isDead() && resolveDeath(p)) return;
        stop(p, reasonKey, Ending.AUTOMATIC);
    }
    public void stopManually(Player p) {
        if (!deaths.isEmpty() && p.isDead() && resolveDeath(p)) return;
        UUID before = flightToken(p);
        finishMovement(p);
        if ((before != null && !before.equals(flightToken(p))) || applyConfirmedMode(p)) return;
        if (!busy(p.getUniqueId())) {
            host.message(p, "flight.inactive");
            return;
        }
        stop(p, active(p.getUniqueId()) ? "flight.stopped" : "flight.startCancelled", Ending.MANUAL);
    }
    private void stop(Player p, String reasonKey, Ending ending) {
        long now = clock.getAsLong();
        finishMovement(p);
        stop(p, reasonKey, ending, now);
    }
    private void stop(Player p, String reasonKey, Ending ending, long at) {
        DeathNotice death = deaths.get(p);
        if (death != null && death.precedes(flightToken(p), at) && p.isDead() && resolveDeath(p)) return;
        settleStop(p, reasonKey, ending, remainingAt(p, at));
    }
    private long remainingAt(Player player, long at) {
        Session session = sessions.get(player.getUniqueId());
        return session != null && session.player == player ? session.meter.remainingMillisAt(at) : 0;
    }
    private void settleStop(Player p, String reasonKey, Ending ending, long left) {
        modeChanges.remove(p);
        UUID id = p.getUniqueId();
        Request request = pending.get(id);
        if (request != null && request.player() == p) {
            pending.remove(id);
            movements.remove(id);
            release(id, request.token(), reasonKey);
            // This request never granted flight. Any existing landing belongs to the previous session.
            return;
        }
        Session s = sessions.get(id);
        if (s != null && s.player == p) {
            sessions.remove(id);
            movements.remove(id);
            tickOrder = null;
            boolean alreadyExpired = ending == Ending.MANUAL && left == 0;
            String message = reasonKey != null && left == 0 ? "flight.exhausted" : reasonKey;
            // Enqueue settlement even if another plugin causes an exception while flight flags are reset.
            UUID token = s.token;
            try { host.persist(store -> { store.checkpoint(id, token, left, true); confirm(id, message); return null; }); }
            finally { revoke(s, alreadyExpired ? Ending.AUTOMATIC : ending); }
        }
    }
    private void revoke(Session s, Ending ending) {
        Player p = s.player;
        try {
            clearOwnedFlight(p, ending);
        } finally {
            try {
                if (ending == Ending.MANUAL || ending == Ending.NATIVE_MODE) {
                    boolean retryManualReset = ending == Ending.MANUAL && ownsGrant(p.getPersistentDataContainer(), OWN_FLIGHT);
                    landings.clearAfterStop(p, retryManualReset);
                }
            } finally { removeBar(s); }
        }
    }
    private void clearOwnedFlight(Player p, Ending ending) {
        var data = p.getPersistentDataContainer();
        if (!ownsGrant(data, OWN_FLIGHT)) {
            data.remove(OWN_FLIGHT);
            return;
        }
        if (!resettingFlight.add(p)) return;
        try {
            if (ending == Ending.NATIVE_MODE || !survival(p)) {
                data.remove(OWN_FLIGHT);
                return;
            }
            try { p.setFlying(false); }
            finally {
                // An ability update can hand the player over to a native mode or another owner.
                if (survival(p) && ownsGrant(data, OWN_FLIGHT)) p.setAllowFlight(false);
            }
            if (!ownsGrant(data, OWN_FLIGHT)) return;
            data.remove(OWN_FLIGHT);
            boolean automatic = ending == Ending.AUTOMATIC || ending == Ending.MOVING
                    || (ending == Ending.RESTORED && !landings.hasAllowance(p));
            if (automatic && survival(p) && !p.getAllowFlight()) {
                p.setFallDistance(0);
                if (ending == Ending.MOVING) landings.grantOnArrival(p);
                else landings.grant(p);
            }
        } finally { resettingFlight.remove(p); }
    }
    private UUID flightToken(Player player) {
        UUID id = player.getUniqueId();
        Session session = sessions.get(id);
        if (session != null && session.player == player) return session.token;
        Request request = pending.get(id);
        return request != null && request.player() == player ? request.token() : null;
    }
    private boolean applyConfirmedMode(Player player) {
        ModeChange change = modeChanges.get(player);
        if (change == null || change.event().isCancelled() || player.getGameMode() != change.event().getNewGameMode()) return false;
        DeathNotice death = deaths.get(player);
        // A later mode must wait for an earlier, still cancellable death on this session.
        if (death != null && death.earlierMode() != change && change.token().equals(death.token())
                && !death.event().isCancelled()) return false;
        modeChanges.remove(player);
        if (!change.token().equals(flightToken(player))) return false;
        settleStop(player, "flight.gameModeChanged", survival(player) ? Ending.AUTOMATIC : Ending.NATIVE_MODE, change.remaining());
        return true;
    }
    private boolean resolveDeath(Player player) {
        DeathNotice notice = deaths.remove(player);
        if (notice == null || notice.event().isCancelled() || !Objects.equals(notice.token(), flightToken(player))) return false;
        if (notice.token() != null) {
            boolean earlierMode = notice.earlierMode() != null && notice.earlierMode() == modeChanges.get(player);
            if (!earlierMode || !applyConfirmedMode(player)) settleStop(player, null, Ending.DEATH, notice.remaining());
        }
        landings.clear(player);
        return true;
    }
    private void finishDeaths() {
        if (deaths.isEmpty()) return;
        for (DeathNotice notice : List.copyOf(deaths.values())) {
            Player player = notice.event().getEntity();
            if (deaths.get(player) == notice) resolveDeath(player);
        }
    }
    private void finishModeChanges() {
        if (modeChanges.isEmpty()) return;
        for (ModeChange change : List.copyOf(modeChanges.values())) {
            Player player = change.event().getPlayer();
            if (modeChanges.get(player) != change) continue;
            try { applyConfirmedMode(player); }
            finally { modeChanges.remove(player, change); }
        }
    }
    static boolean ownsGrant(PersistentDataContainer data, NamespacedKey key) {
        return data.has(key, PersistentDataType.BYTE) && Byte.valueOf((byte) 1).equals(data.get(key, PersistentDataType.BYTE));
    }

    void restorePlayer(Player p) {
        if (closed) return;
        UUID id = p.getUniqueId();
        Player connected = host.onlinePlayer(id);
        if (connected != p && (connected != null || !p.isOnline())) return;
        applyConfirmedMode(p);
        Session session = sessions.get(id);
        Request request = pending.get(id);
        if (session != null && session.player != p) {
            stop(session.player, null);
            landings.suspend(session.player);
        } else if (request != null && request.player() != p) {
            stop(request.player(), null);
        }
        var data = p.getPersistentDataContainer();
        if (!active(id) && data.has(OWN_FLIGHT)) {
            if (p.getAllowFlight() || p.isFlying()) clearOwnedFlight(p, Ending.RESTORED);
            else data.remove(OWN_FLIGHT);
        }
        if (!closed) landings.resume(p);
    }
    @EventHandler(priority = EventPriority.LOWEST)
    public void join(PlayerJoinEvent event) { guarded(() -> restorePlayer(event.getPlayer())); }
    public void tick() {
        if (closed) return;
        finishDeaths();
        finishModeChanges();
        if (!movements.isEmpty() && !pending.isEmpty()) {
            for (Request request : List.copyOf(pending.values())) finishMovement(request.player());
        }
        if (closed) return;
        ticks++;
        long now = clock.getAsLong();
        if (saving != null && !saving.isDone() && now - savingSince > 10_000_000_000L)
            throw new IllegalStateException("Saving flight usage has stalled for more than ten seconds.");
        // Bukkit and integration callbacks can synchronously end a session during this pass.
        if (tickOrder == null) tickOrder = List.copyOf(sessions.values());
        List<End> endings = null;
        for (Session s : tickOrder) {
            if (sessions.get(s.id) != s) continue;
            String reason = tickSession(s, now);
            if (reason != null) {
                if (endings == null) endings = new ArrayList<>();
                endings.add(new End(s, reason));
            }
        }
        if (endings != null) finishTick(endings, now);
        if (ticks % checkpointTicks == 0 && (saving == null || saving.isDone())) saveBatch(now);
        landings.tick(now);
    }
    private String tickSession(Session s, long now) {
        Player player = s.player;
        Movement move = movements.remove(s.id);
        if (move != null && (move.event().getPlayer() != player || !move.token().equals(s.token))) move = null;
        boolean validate = ticks % 5 == s.validationPhase;
        Location position = move != null || validate ? player.getLocation() : null;
        boolean checkArrival = move != null && position != null && move.checksClaim(position);
        if (checkArrival) {
            String issue = arrivalIssue(player, position);
            if (sessions.get(s.id) != s) return null;
            if (issue != null) {
                stop(player, issue, Ending.MOVING, move.at());
                return null;
            }
        }
        boolean lost = validate && (!player.getAllowFlight() || !(checkArrival ? canUse(player) : valid(player, position)));
        if (sessions.get(s.id) != s) return null;
        if (move == null && lost) return "flight.accessLost";

        // The move and this tick now refer to the same actual position. Sample contact once.
        // A new move raised inside the provider has its own timestamp and will be confirmed separately.
        if (movements.containsKey(s.id)) {
            if (move != null && position != null && position.getWorld() == player.getWorld()) {
                boolean supported = GroundProbe.isSupportedAt(player, position);
                if (sessions.get(s.id) == s) s.meter.update(move.at(), !supported);
            }
            return null;
        }
        boolean supported = grounded.test(player);
        if (sessions.get(s.id) != s) return null;
        if (move != null) s.meter.update(move.at(), !supported);
        if (lost) return "flight.accessLost";
        if (!movements.containsKey(s.id)) s.meter.update(now, !supported);
        if (s.meter.exhausted()) return "flight.exhausted";
        updateBar(s);
        return null;
    }
    private boolean awaitsDecision(Session session) {
        return (!deaths.isEmpty() && deaths.containsKey(session.player))
                || (!modeChanges.isEmpty() && modeChanges.containsKey(session.player));
    }

    private void finishTick(List<End> endings, long now) {
        var batch = new ArrayList<CreditStore.Checkpoint>(endings.size());
        var notices = new ArrayList<Notice>(endings.size());
        for (var next = endings.iterator(); next.hasNext();) {
            End end = next.next();
            Session s = end.session();
            if (awaitsDecision(s) || !sessions.remove(s.id, s)) {
                next.remove(); // A callback has settled this session or raised a cancellable event.
                continue;
            }
            movements.remove(s.id);
            s.meter.update(now, false);
            batch.add(new CreditStore.Checkpoint(s.id, s.token, s.meter.remainingMillis(), true));
            notices.add(new Notice(s.id, s.meter.exhausted() ? "flight.exhausted" : end.messageKey()));
        }
        if (batch.isEmpty()) return;
        tickOrder = null;
        try { host.persist(store -> {
            store.checkpointAll(batch);
            host.onMain(() -> {
                for (Notice notice : notices) notifyOnline(notice.player(), notice.message());
            });
            return null;
        }); }
        finally {
            Throwable failure = null;
            for (End end : endings) {
                try {
                    revoke(end.session(), Ending.AUTOMATIC);
                } catch (RuntimeException | LinkageError ex) {
                    failure = collectFailure(failure, ex);
                }
            }
            if (failure != null) host.failClosed(failure);
        }
    }
    private void saveBatch(long now) {
        if (sessions.isEmpty()) return;
        List<CreditStore.Checkpoint> writes = null;
        for (Session s : sessions.values()) {
            // Only a confirmed interval can reach SQLite. Reentrant events are resolved on the next pass.
            if (awaitsDecision(s)) continue;
            long left = s.meter.remainingMillis();
            if (left != s.submitted) {
                if (writes == null) writes = new ArrayList<>();
                writes.add(new CreditStore.Checkpoint(s.id, s.token, left, false));
                s.submitted = left;
            }
        }
        if (writes == null) return;
        // The writer takes sole ownership of this batch.
        List<CreditStore.Checkpoint> batch = writes;
        savingSince = now;
        saving = host.database().critical(store -> { store.checkpointAll(batch); return null; });
        saving.whenComplete((unused, error) -> {
            if (error != null) host.onMain(() -> { if (!closed) host.failClosed(error); });
        });
    }
    private void attachBar(Session s) {
        try {
            BossBar bar = host.createFlightBar();
            if (sessions.get(s.id) != s || bar == null) return;
            s.bar = bar;
            bar.addPlayer(s.player);
            if (sessions.get(s.id) == s) updateBar(s);
        } catch (RuntimeException ex) {
            Chat.displayFailure("Could not attach a flight bar.", ex);
            removeBar(s);
        }
    }

    private void removeBar(Session s) {
        BossBar bar = s.bar;
        s.bar = null;
        if (bar == null) return;
        try { bar.removeAll(); }
        catch (RuntimeException ex) { Chat.displayFailure("Could not detach a flight bar.", ex); }
    }

    private void updateBar(Session s) {
        BossBar bar = s.bar;
        if (bar == null) return;
        try { renderBar(s, bar); }
        catch (RuntimeException ex) {
            Chat.displayFailure("Could not update a flight bar.", ex);
            removeBar(s);
        }
    }
    private void renderBar(Session s, BossBar bar) {
        long remaining = s.meter.remainingMillis();
        long second = Math.ceilDiv(remaining, 1000);
        Language language = Language.forLocale(s.player.locale());
        if (s.shownSecond != second || s.shownConsuming != s.meter.consuming() || s.shownLanguage != language) {
            s.shownSecond = second;
            s.shownConsuming = s.meter.consuming();
            s.shownLanguage = language;
            ChatColor labelColor = s.shownConsuming ? ChatColor.AQUA : ChatColor.GRAY;
            bar.setTitle(labelColor + language.text(s.shownConsuming ? "bar.active" : "bar.paused")
                    + ChatColor.DARK_GRAY + "  •  " + ChatColor.WHITE + ChatColor.BOLD + Amounts.clock(remaining));
            bar.setColor(!s.shownConsuming ? BarColor.WHITE
                    : remaining <= 30_000 ? BarColor.RED : remaining <= 120_000 ? BarColor.YELLOW : BarColor.GREEN);
        } else if (!s.shownConsuming || ticks % 5 != 0) {
            return;
        }
        // State and clock changes refresh the fill immediately. Between them it updates every five ticks.
        bar.setProgress(Math.max(0, Math.min(1, remaining / (double) s.initial)));
    }
    private void guarded(Runnable action) {
        if (closed) return;
        try { action.run(); } catch (RuntimeException | LinkageError ex) { host.failClosed(ex); }
    }
    private String arrivalIssue(Player player, Location at) {
        // Movement is accounted at its original timestamp. A later quit or death has its own boundary.
        if (!hasFlightAccess(player)) return "flight.accessLost";
        return allowedHere(player, at) ? null : "flight.leftClaim";
    }
    private void checkDestination(Player p, Location destination, boolean checkClaim, Ending ending, long at) {
        if (applyConfirmedMode(p)) return;
        UUID id = p.getUniqueId();
        Session session = sessions.get(id);
        Request request = pending.get(id);
        if ((session == null || session.player != p) && (request == null || request.player() != p)) return;
        String reason = checkClaim ? arrivalIssue(p, destination) : null;
        if (sessions.get(id) != session || pending.get(id) != request) return;
        if (reason != null) {
            stop(p, reason, ending, at);
        } else if (session != null && destination != null && destination.getWorld() == p.getWorld()) {
            boolean supported = ending == Ending.MOVING
                    ? GroundProbe.isSupportedAt(p, destination) : grounded.test(p);
            if (sessions.get(id) != session) return;
            boolean wasConsuming = session.meter.consuming();
            session.meter.update(at, !supported);
            if (!awaitsDecision(session)) {
                if (session.meter.exhausted()) stop(p, "flight.exhausted", ending, at);
                else if (wasConsuming != session.meter.consuming()) updateBar(session);
            }
        }
    }
    // A movement is provisional during event dispatch. Settle its timestamp against the server's
    // actual position before processing the next move, tick or flight termination. Balance reads only project it.
    private void recordMovement(PlayerMoveEvent event, boolean changedPosition) {
        Player player = event.getPlayer();
        long at = clock.getAsLong();
        UUID id = player.getUniqueId();
        UUID token = flightToken(player);
        Location from = event.getFrom();
        // Both event locations are mutable. Keep the original block and session before calling other plugins.
        Movement next = token == null ? null : new Movement(event, token, at, from);
        Movement previous = movements.get(id);
        if (previous != null && previous.event().getPlayer() == player)
            confirmMovement(previous, from);
        if (changedPosition && !event.isCancelled()) landings.leaving(player, from);
        if (next != null && token.equals(flightToken(player))) movements.putIfAbsent(id, next);
    }

    private static boolean sameBlock(Location a, Location b) {
        return a.getWorld() == b.getWorld() && a.getBlockX() == b.getBlockX()
                && a.getBlockY() == b.getBlockY() && a.getBlockZ() == b.getBlockZ();
    }

    private void confirmMovement(Movement movement, Location actual) {
        PlayerMoveEvent event = movement.event();
        Player player = event.getPlayer();
        UUID id = player.getUniqueId();
        if (!movements.remove(id, movement) || !movement.token().equals(flightToken(player))) return;
        if (actual == null) return;
        // A cancelled teleport can land at a modified getFrom(). The server position decides access.
        checkDestination(player, actual, movement.checksClaim(actual), Ending.MOVING, movement.at());
    }

    private void finishMovement(Player player) {
        if (movements.isEmpty()) return;
        Movement move = movements.get(player.getUniqueId());
        if (move != null && move.event().getPlayer() == player) confirmMovement(move, player.getLocation());
    }

    private Throwable finishOutstandingEvents() {
        if (deaths.isEmpty() && movements.isEmpty() && modeChanges.isEmpty()) return null;
        Set<Player> players = Collections.newSetFromMap(new IdentityHashMap<>());
        players.addAll(deaths.keySet());
        players.addAll(modeChanges.keySet());
        for (Movement move : movements.values()) players.add(move.event().getPlayer());
        Throwable failure = null;
        for (Player player : players) {
            try {
                if (!resolveDeath(player)) {
                    finishMovement(player);
                    applyConfirmedMode(player);
                }
            } catch (RuntimeException | LinkageError ex) {
                failure = collectFailure(failure, ex);
            }
        }
        return failure;
    }

    private static Throwable collectFailure(Throwable previous, Throwable next) {
        if (previous == null) return next;
        if (previous != next) previous.addSuppressed(next);
        return previous;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void move(PlayerMoveEvent e) {
        Player player = e.getPlayer();
        if (!tracksMovement(player)) return;
        if (e.hasChangedPosition()) guarded(() -> recordMovement(e, true));
        else if (!movements.isEmpty()) guarded(() -> finishMovement(player));
    }
    private boolean tracksMovement(Player player) {
        UUID id = player.getUniqueId();
        Session session = sessions.get(id);
        Request request = pending.get(id);
        return (session != null && session.player == player)
                || (request != null && request.player() == player) || landings.tracks(player);
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void teleport(PlayerTeleportEvent e) {
        if (tracksMovement(e.getPlayer())) guarded(() -> recordMovement(e, e.hasChangedPosition()));
    }
    @EventHandler(priority = EventPriority.LOWEST)
    void beforeFall(EntityDamageEvent e) {
        if (!movements.isEmpty() && e.getCause() == EntityDamageEvent.DamageCause.FALL && e.getEntity() instanceof Player p)
            guarded(() -> finishMovement(p));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void gameMode(PlayerGameModeChangeEvent e) {
        guarded(() -> {
            Player player = e.getPlayer();
            long at = clock.getAsLong();
            finishMovement(player);
            applyConfirmedMode(player);
            UUID token = flightToken(player);
            // Bukkit applies the requested mode after event dispatch. A later listener may still cancel it.
            if (token != null) modeChanges.put(player, new ModeChange(e, token, remainingAt(player, at)));
        });
    }
    @EventHandler public void quit(PlayerQuitEvent e) {
        guarded(() -> {
            Player player = e.getPlayer();
            if (!resolveDeath(player)) {
                applyConfirmedMode(player);
                stop(player, null);
                landings.suspend(player);
            }
        });
    }
    @EventHandler(priority = EventPriority.MONITOR)
    public void death(PlayerDeathEvent e) {
        guarded(() -> {
            Player player = e.getEntity();
            long at = clock.getAsLong();
            finishMovement(player);
            applyConfirmedMode(player);
            UUID token = flightToken(player);
            // Paper can revive a player by cancelling this event after our listener returns.
            if (token != null || landings.hasAllowance(player)) {
                deaths.put(player, new DeathNotice(e, token, at, remainingAt(player, at), modeChanges.get(player)));
            }
        });
    }
    @EventHandler public void world(PlayerChangedWorldEvent e) {
        guarded(() -> {
            Player p = e.getPlayer();
            long at = clock.getAsLong();
            finishMovement(p);
            checkDestination(p, p.getLocation(), true, Ending.AUTOMATIC, at);
        });
    }
    @EventHandler public void respawn(PlayerRespawnEvent e) {
        guarded(() -> {
            Player player = e.getPlayer();
            if (!resolveDeath(player)) {
                applyConfirmedMode(player);
                stop(player, null, Ending.DEATH);
                landings.clear(player);
            }
        });
    }
    @EventHandler public void dependencyDisabled(PluginDisableEvent e) {
        if (!closed && Set.of("GriefDefender", "LuckPerms", "PlayTimeManager").contains(e.getPlugin().getName())) host.dependencyLost();
    }
    public void stopAll(boolean shutdown) {
        if (shutdown) closed = true;
        Throwable failure = finishOutstandingEvents();
        deaths.clear();
        movements.clear();
        modeChanges.clear();
        // One transaction for all active sessions; do not depend on callbacks running during shutdown.
        List<Session> ending = List.copyOf(sessions.values());
        sessions.clear();
        tickOrder = null;
        List<CreditStore.Checkpoint> batch = new ArrayList<>(ending.size());
        long now = clock.getAsLong();
        for (Session s : ending) {
            s.meter.update(now, false);
            batch.add(new CreditStore.Checkpoint(s.id, s.token, s.meter.remainingMillis(), true));
        }
        Map<UUID, UUID> cancelled = new HashMap<>(pending.size());
        pending.forEach((id, request) -> cancelled.put(id, request.token()));
        pending.clear();
        if (!batch.isEmpty() || !cancelled.isEmpty()) {
            try { host.persist(store -> { store.settle(batch, cancelled); return null; }); }
            catch (RuntimeException | LinkageError ex) { failure = collectFailure(failure, ex); }
        }
        for (Session s : ending) {
            try { revoke(s, Ending.AUTOMATIC); }
            catch (RuntimeException | LinkageError ex) { failure = collectFailure(failure, ex); }
        }
        if (shutdown) {
            try { landings.suspendAll(); }
            catch (RuntimeException | LinkageError ex) { failure = collectFailure(failure, ex); }
        }
        if (failure != null) host.failClosed(failure);
    }
}
