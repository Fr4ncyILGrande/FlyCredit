package it.flycredit;

import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.util.BoundingBox;

/** Checks server collision shapes, never the spoofable Player.isOnGround packet flag. */
final class GroundProbe {
    // A thin slice resolves contact without treating a visible gap as a landing.
    private static final double CONTACT_DEPTH = 1.0e-6;
    private static final double EDGE_INSET = 1.0e-7;

    private GroundProbe() {}
    static boolean isSupported(Player player) {
        return isSupported(player, 0, 0, 0);
    }
    static boolean isSupportedAt(Player player, Location destination) {
        return isSupported(player, destination.getX() - player.getX(), destination.getY() - player.getY(),
                destination.getZ() - player.getZ());
    }
    private static boolean isSupported(Player player, double dx, double dy, double dz) {
        BoundingBox body = player.getBoundingBox();
        double inset = Math.min(EDGE_INSET, Math.min(body.getWidthX(), body.getWidthZ()) / 4);
        double sole = body.getMinY() + dy;
        BoundingBox feet = new BoundingBox(body.getMinX() + dx + inset, sole - CONTACT_DEPTH, body.getMinZ() + dz + inset,
                body.getMaxX() + dx - inset, sole, body.getMaxZ() + dz - inset);
        World world = player.getWorld();
        int minX = Location.locToBlock(feet.getMinX()) >> 4, maxX = Location.locToBlock(feet.getMaxX()) >> 4;
        int minZ = Location.locToBlock(feet.getMinZ()) >> 4, maxZ = Location.locToBlock(feet.getMaxZ()) >> 4;
        if (minX == maxX && minZ == maxZ) return world.isChunkLoaded(minX, minZ) && onSurface(player, feet);
        // A loaded portion of the footprint can support a player at a chunk boundary.
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                if (!world.isChunkLoaded(x, z)) continue;
                BoundingBox part = clip(feet, x * 16.0, z * 16.0, (x + 1) * 16.0, (z + 1) * 16.0);
                if (part != null && onSurface(player, part)) return true;
            }
        }
        return false;
    }

    private static boolean onSurface(Player player, BoundingBox feet) {
        if (!player.wouldCollideUsing(feet)) return false;
        if (!player.wouldCollideUsing(feet.clone().shift(0, CONTACT_DEPTH, 0))) return true;
        // A vertical wall can intersect both slices. At the world border check the part still inside it.
        WorldBorder border = player.getWorld().getWorldBorder();
        Location center = border.getCenter();
        double half = border.getSize() / 2;
        BoundingBox inside = clip(feet, center.getX() - half + EDGE_INSET, center.getZ() - half + EDGE_INSET,
                center.getX() + half - EDGE_INSET, center.getZ() + half - EDGE_INSET);
        if (inside == null) return false;
        if (!inside.equals(feet) && touchesTop(player, inside)) return true;
        // A stair riser or a wall can mask a floor under the same footprint. Check small
        // portions at its edges and center, requiring clear space above each contact.
        double width = Math.min(1.0e-4, inside.getWidthX());
        double depth = Math.min(1.0e-4, inside.getWidthZ());
        for (int i = 0; i <= 2; i++) {
            double x = inside.getMinX() + (inside.getWidthX() - width) * i / 2;
            for (int j = 0; j <= 2; j++) {
                double z = inside.getMinZ() + (inside.getWidthZ() - depth) * j / 2;
                if (touchesTop(player, new BoundingBox(x, inside.getMinY(), z, x + width, inside.getMaxY(), z + depth))) return true;
            }
        }
        // A narrow post can sit between those points while a wall clips a different part of the foot.
        // Test whole quarters for a top face, still using the player's contextual collision shape.
        double middleX = inside.getCenterX(), middleZ = inside.getCenterZ();
        for (int i = 0; i < 2; i++) {
            double left = i == 0 ? inside.getMinX() : middleX;
            double right = i == 0 ? middleX : inside.getMaxX();
            for (int j = 0; j < 2; j++) {
                double near = j == 0 ? inside.getMinZ() : middleZ;
                double far = j == 0 ? middleZ : inside.getMaxZ();
                if (touchesTop(player, new BoundingBox(left, inside.getMinY(), near, right, inside.getMaxY(), far))) return true;
            }
        }
        return false;
    }

    private static boolean touchesTop(Player player, BoundingBox feet) {
        return player.wouldCollideUsing(feet) && !player.wouldCollideUsing(feet.clone().shift(0, CONTACT_DEPTH, 0));
    }

    private static BoundingBox clip(BoundingBox feet, double left, double near, double right, double far) {
        double x = Math.max(left, feet.getMinX()), z = Math.max(near, feet.getMinZ());
        double endX = Math.min(right, feet.getMaxX()), endZ = Math.min(far, feet.getMaxZ());
        return x < endX && z < endZ ? new BoundingBox(x, feet.getMinY(), z, endX, feet.getMaxY(), endZ) : null;
    }
}
