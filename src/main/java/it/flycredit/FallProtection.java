package it.flycredit;

import com.destroystokyo.paper.event.player.PlayerJumpEvent;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityPotionEffectEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

/** One landing per flight. The remaining online time is saved with the player on logout. */
final class FallProtection implements Listener {
    interface SlowFall {
        boolean apply(Player player, int ticks);
        void remove(Player player, int maximumTicks);
        default boolean concerns(EntityPotionEffectEvent event) {
            return event.getModifiedType() == PotionEffectType.SLOW_FALLING;
        }
    }

    static final SlowFall BUKKIT_EFFECT = new SlowFall() {
        public boolean apply(Player player, int ticks) {
            if (player.hasPotionEffect(PotionEffectType.SLOW_FALLING)) return false;
            return player.addPotionEffect(new PotionEffect(PotionEffectType.SLOW_FALLING, ticks, 0, false, false, false))
                    && matchesGrant(player.getPotionEffect(PotionEffectType.SLOW_FALLING), ticks);
        }
        public void remove(Player player, int maximumTicks) {
            if (matchesGrant(player.getPotionEffect(PotionEffectType.SLOW_FALLING), maximumTicks))
                player.removePotionEffect(PotionEffectType.SLOW_FALLING);
        }
    };

    private static final NamespacedKey REMAINING = NamespacedKey.fromString("flycredit:fall_remaining_ns");
    private static final NamespacedKey OWN_EFFECT = NamespacedKey.fromString("flycredit:fall_owns_effect");
    private static final NamespacedKey EFFECT_TICKS = NamespacedKey.fromString("flycredit:fall_effect_ticks");
    private static final int LEGACY_MAX_TICKS = 60 * 20;

    static boolean matchesGrant(PotionEffect active, int maximumTicks) {
        return active != null && active.getDuration() > 0 && active.getDuration() <= maximumTicks
                && active.getAmplifier() == 0 && !active.isAmbient() && !active.hasParticles() && !active.hasIcon();
    }
    private static final long TICK_NANOS = 50_000_000L;
    private record Window(long until) {}
    private final Map<Player, Window> deadlines = new IdentityHashMap<>();
    private List<Player> trackedPlayers;
    private final Map<Player, List<EntityPotionEffectEvent>> effectChanges = new IdentityHashMap<>();
    private final LongSupplier clock;
    private final Predicate<Player> grounded;
    private final Function<UUID, Player> online;
    private final SlowFall effect;
    private final long duration;
    private boolean retired;

    FallProtection(LongSupplier clock, Predicate<Player> grounded, Function<UUID, Player> online,
                   int seconds, SlowFall effect) {
        this.clock = clock;
        this.grounded = grounded;
        this.online = online;
        this.effect = effect;
        duration = Math.clamp(seconds, 1, 60) * 1_000_000_000L;
    }

    void grant(Player player) {
        if (!retired && !landed(player)) grantOnArrival(player);
    }

    // A move or teleport event still exposes the source position. The next tick checks the actual landing.
    void grantOnArrival(Player player) {
        if (!retired && !player.isDead()) {
            track(player, clock.getAsLong() + duration);
        }
    }

    private boolean landed(Player p) {
        return p.isDead() || p.isInsideVehicle() || p.isInWater() || p.isInLava() || p.isClimbing()
                || p.isGliding() || p.isFlying() || p.getGameMode() == GameMode.CREATIVE
                || p.getGameMode() == GameMode.SPECTATOR || grounded.test(p);
    }

    boolean hasAllowance(Player player) {
        return tracks(player) || player.getPersistentDataContainer().has(REMAINING);
    }

    boolean tracks(Player player) { return deadlines.containsKey(player); }

    private void track(Player player, long deadline) {
        if (deadlines.put(player, new Window(deadline)) == null) trackedPlayers = null;
    }

    private Window take(Player player) {
        Window old = deadlines.remove(player);
        if (old != null) trackedPlayers = null;
        return old;
    }

    private List<Player> players() {
        if (trackedPlayers == null) trackedPlayers = List.copyOf(deadlines.keySet());
        return trackedPlayers;
    }

    void leaving(Player player, Location from) {
        // Fall damage for the arrival can still fire after PlayerMoveEvent. The source of the
        // following move is already confirmed, even if the scheduler has not ticked in between.
        Window previous = deadlines.get(player);
        if (previous != null && from.getWorld() == player.getWorld() && GroundProbe.isSupportedAt(player, from)
                && deadlines.get(player) == previous) clear(player);
    }

    void tick(long now) {
        if (!effectChanges.isEmpty()) List.copyOf(effectChanges.keySet()).forEach(this::finishEffectChanges);
        if (deadlines.isEmpty()) return;
        for (Player player : players()) {
            Window deadline = deadlines.get(player);
            if (deadline == null) continue;
            boolean connected = online.apply(player.getUniqueId()) == player;
            if (connected && deadline.until() - now > 0 && !landed(player)) continue;
            // Another synchronous callback may already have granted a fresh landing.
            if (deadlines.get(player) == deadline) {
                take(player);
                if (connected) forget(player);
            }
        }
    }

    void suspend(Player player) {
        finishEffectChanges(player);
        Window deadline = deadlines.get(player);
        if (deadline == null) return; // A second quit/disable callback must not renew a saved landing.
        boolean ended = deadline.until() - clock.getAsLong() <= 0 || landed(player);
        if (deadlines.get(player) != deadline) return;
        long left = deadline.until() - clock.getAsLong();
        take(player);
        if (ended || left <= 0) {
            forget(player);
            return;
        }
        var data = player.getPersistentDataContainer();
        data.set(REMAINING, PersistentDataType.LONG, left);
        if (!FlightService.ownsGrant(data, OWN_EFFECT)) {
            data.remove(OWN_EFFECT);
            data.remove(EFFECT_TICKS);
            int ticks = (int) Math.ceilDiv(left, TICK_NANOS);
            if (effect.apply(player, ticks)) {
                // Applying an effect can synchronously clear or replace this landing window.
                if (!tracks(player) && data.has(REMAINING, PersistentDataType.LONG)
                        && data.getOrDefault(REMAINING, PersistentDataType.LONG, 0L) == left) {
                    data.set(EFFECT_TICKS, PersistentDataType.INTEGER, ticks);
                    data.set(OWN_EFFECT, PersistentDataType.BYTE, (byte) 1);
                } else if (!FlightService.ownsGrant(data, OWN_EFFECT)) {
                    effect.remove(player, ticks);
                }
            }
        }
    }

    void suspendAll() {
        retired = true;
        IllegalStateException failures = null;
        Iterable<Player> affected = players();
        if (!effectChanges.isEmpty()) {
            var all = Collections.newSetFromMap(new IdentityHashMap<Player, Boolean>());
            all.addAll(players());
            all.addAll(effectChanges.keySet());
            affected = all;
        }
        for (Player player : affected) {
            try {
                finishEffectChanges(player);
                if (online.apply(player.getUniqueId()) == player) suspend(player);
                else take(player);
            } catch (RuntimeException | LinkageError error) {
                if (failures == null) failures = new IllegalStateException("Could not save fall protection for every player.");
                failures.addSuppressed(error);
            }
        }
        deadlines.clear();
        effectChanges.clear();
        trackedPlayers = null;
        if (failures != null) throw failures;
    }

    void resume(Player player) {
        if (retired) return;
        finishEffectChanges(player);
        if (tracks(player)) return;
        var data = player.getPersistentDataContainer();
        if (!data.has(REMAINING)) {
            if (data.has(OWN_EFFECT) || data.has(EFFECT_TICKS)) forget(player);
            return;
        }
        if (!data.has(REMAINING, PersistentDataType.LONG)) { clear(player); return; }
        long saved = data.getOrDefault(REMAINING, PersistentDataType.LONG, 0L);
        long left = Math.min(saved, duration);
        long deadline = clock.getAsLong() + left;
        boolean ended = left <= 0 || landed(player);
        if (retired || tracks(player) || !data.has(REMAINING, PersistentDataType.LONG)
                || data.getOrDefault(REMAINING, PersistentDataType.LONG, 0L) != saved) return;
        if (ended || deadline - clock.getAsLong() <= 0) {
            clear(player);
            return;
        }
        // The next player save records a spent allowance until an orderly logout records the remainder.
        data.set(REMAINING, PersistentDataType.LONG, 0L);
        track(player, deadline);
    }

    boolean clear(Player player) {
        take(player);
        return forget(player);
    }

    void clearAfterStop(Player player, boolean retryManualReset) {
        try { clear(player); }
        finally {
            // The spent marker survives a reload if resetting the flight ability must be retried.
            if (retryManualReset) player.getPersistentDataContainer().set(REMAINING, PersistentDataType.LONG, 0L);
        }
    }

    private boolean forget(Player player) {
        finishEffectChanges(player);
        var data = player.getPersistentDataContainer();
        data.remove(REMAINING);
        boolean owned = FlightService.ownsGrant(data, OWN_EFFECT);
        int limit = LEGACY_MAX_TICKS;
        if (data.has(EFFECT_TICKS)) {
            limit = data.has(EFFECT_TICKS, PersistentDataType.INTEGER)
                    ? data.getOrDefault(EFFECT_TICKS, PersistentDataType.INTEGER, 0) : 0;
            data.remove(EFFECT_TICKS);
        }
        data.remove(OWN_EFFECT);
        if (!owned || limit <= 0 || limit > LEGACY_MAX_TICKS) return false;
        effect.remove(player, limit);
        return true;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void jump(PlayerJumpEvent event) {
        if (retired) return;
        Player player = event.getPlayer();
        if (tracks(player)) clear(player);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void fall(EntityDamageEvent event) {
        if (retired || event.getCause() != EntityDamageEvent.DamageCause.FALL || !(event.getEntity() instanceof Player player)) return;
        Window window = take(player);
        if (window == null) return;
        if (window.until() - clock.getAsLong() > 0) event.setCancelled(true);
        forget(player);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    public void effectChanged(EntityPotionEffectEvent event) {
        if (retired || !(event.getEntity() instanceof Player player) || !effect.concerns(event)) return;
        var pending = effectChanges.get(player);
        if (pending == null) {
            var data = player.getPersistentDataContainer();
            if (!FlightService.ownsGrant(data, OWN_EFFECT)) return;
            // The server can save the player before the next tick. Never save an uncertain effect as ours.
            data.remove(OWN_EFFECT);
            pending = new ArrayList<>(1);
            effectChanges.put(player, pending);
        }
        pending.add(event);
    }

    private void finishEffectChanges(Player player) {
        var pending = effectChanges.remove(player);
        if (pending == null) return;
        var data = player.getPersistentDataContainer();
        for (var event : pending) {
            if (!event.isCancelled() && (event.getAction() != EntityPotionEffectEvent.Action.CHANGED || event.isOverride())) {
                data.remove(EFFECT_TICKS);
                return;
            }
        }
        // Every attempt was vetoed, so the original effect and its duration bound still belong to us.
        data.set(OWN_EFFECT, PersistentDataType.BYTE, (byte) 1);
    }
}
