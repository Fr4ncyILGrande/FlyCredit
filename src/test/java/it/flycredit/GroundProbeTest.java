package it.flycredit;

import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.util.BoundingBox;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import java.util.List;
import java.util.stream.Stream;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class GroundProbeTest {
    Player player = mock(Player.class);
    World world = mock(World.class);
    WorldBorder border = mock(WorldBorder.class);
    GroundProbeTest() {
        when(player.getWorld()).thenReturn(world);
        when(player.getBoundingBox()).thenReturn(new BoundingBox(0.2, 64, 0.2, 0.8, 65.8, 0.8));
        when(world.getWorldBorder()).thenReturn(border);
        when(border.getCenter()).thenReturn(new Location(world, 0, 0, 0));
        when(border.getSize()).thenReturn(1024.0);
        when(world.isChunkLoaded(anyInt(), anyInt())).thenReturn(true);
    }
    @Test void spoofedClientGroundFlagDoesNotPauseAirborneFlight() {
        when(player.isOnGround()).thenReturn(true);
        assertFalse(GroundProbe.isSupported(player));
        verify(player, never()).isOnGround();
    }

    private void feetAt(double x, double y, double z) {
        when(player.getBoundingBox()).thenReturn(new BoundingBox(x, y, z, x + 0.6, y + 1.8, z + 0.6));
    }

    private void collisions(List<BoundingBox> parts) {
        doAnswer(call -> {
            BoundingBox probe = call.getArgument(0);
            return parts.stream().anyMatch(probe::overlaps);
        }).when(player).wouldCollideUsing(any());
    }

    static Stream<Arguments> surfaces() {
        var block = new BoundingBox(0, 64, 0, 1, 65, 1);
        var bottomSlab = new BoundingBox(0, 64, 0, 1, 64.5, 1);
        var topSlab = new BoundingBox(0, 64.5, 0, 1, 65, 1);
        var stairs = List.of(bottomSlab, new BoundingBox(0.5, 64.5, 0, 1, 65, 1));
        return Stream.of(
                Arguments.of("full block", 0.2, 65, 0.2, List.of(block)),
                Arguments.of("bottom slab", 0.2, 64.5, 0.2, List.of(bottomSlab)),
                Arguments.of("top slab", 0.2, 65, 0.2, List.of(topSlab)),
                Arguments.of("lower stair tread", -0.15, 64.5, 0.2, stairs),
                Arguments.of("upper stair tread", 0.6, 65, 0.2, stairs),
                Arguments.of("carpet", 0.2, 64.0625, 0.2, List.of(new BoundingBox(0, 64, 0, 1, 64.0625, 1))),
                Arguments.of("fence", 0.2, 65.5, 0.2, List.of(new BoundingBox(0.375, 64, 0.375, 0.625, 65.5, 0.625))),
                Arguments.of("corner with only part of a foot supported", 0.9999, 65, 0.9999, List.of(block)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("surfaces")
    void pausesAtTheCollisionTopAndKeepsChargingJustAboveIt(String name, double x, double top, double z,
                                                             List<BoundingBox> parts) {
        collisions(parts);
        feetAt(x, top + 0.01, z);
        assertFalse(GroundProbe.isSupported(player));
        feetAt(x, top + 0.00001, z);
        assertFalse(GroundProbe.isSupported(player));
        feetAt(x, top, z);
        assertTrue(GroundProbe.isSupported(player));
    }

    @Test void emptySideOfAStairAndAnOverheadBlockProvideNoSupport() {
        collisions(List.of(new BoundingBox(0, 64, 0, 1, 64.5, 1),
                new BoundingBox(0.5, 64.5, 0, 1, 65, 1), new BoundingBox(-1, 66, 0, 1, 67, 1)));
        feetAt(-0.1, 65, 0.2);
        assertFalse(GroundProbe.isSupported(player));
    }

    @Test void aVerticalCollisionExtendingUpPastTheSolesIsNotALanding() {
        collisions(List.of(new BoundingBox(0.79, 60, 0, 1, 70, 1)));
        assertFalse(GroundProbe.isSupported(player));
    }
    @Test void unloadedNegativeCoordinateChunkIsNeverQueriedForCollisions() {
        feetAt(-1, 64, -1);
        when(world.isChunkLoaded(-1, -1)).thenReturn(false);
        assertFalse(GroundProbe.isSupported(player));
        verify(player, never()).wouldCollideUsing(any());
    }
    @Test void loadedPartOfTheFootprintSupportsAPlayerAtAnUnloadedChunkBoundary() {
        feetAt(-0.2, 64, 0.2);
        when(world.isChunkLoaded(-1, 0)).thenReturn(false);
        var floor = new BoundingBox(0, 63, 0, 1, 64, 1);
        when(player.wouldCollideUsing(any())).thenAnswer(call -> {
            BoundingBox feet = call.getArgument(0);
            assertTrue(feet.getMinX() >= 0);
            return floor.overlaps(feet);
        });
        assertTrue(GroundProbe.isSupported(player));
    }
    @Test void verticalWorldBorderAndFloorAreDistinguishedWhenBothTouchTheFeet() {
        when(border.getSize()).thenReturn(2.0);
        feetAt(0.7, 64, 0.2);
        var outside = new BoundingBox(1, -100, -1, 2, 100, 1);
        collisions(List.of(outside));
        assertFalse(GroundProbe.isSupported(player));
        collisions(List.of(outside, new BoundingBox(0, 63, 0, 1, 64, 1)));
        assertTrue(GroundProbe.isSupported(player));
    }

    @Test void samplingADestinationLeavesTheOriginalBoundingBoxUntouched() {
        var body = player.getBoundingBox();
        var original = body.clone();
        when(player.getY()).thenReturn(64.0);
        GroundProbe.isSupportedAt(player, new Location(world, 7, 70, 8));
        assertEquals(original, body);
    }

    @Test void aNarrowPostBesideAWallSupportsFeetBetweenTheSamplePoints() {
        var post = new BoundingBox(.375, 63, .375, .625, 64, .625);
        var wall = new BoundingBox(0, 62, 1, 1, 68, 2);
        collisions(List.of(wall, post));
        feetAt(.34, 64, .4001);
        assertTrue(GroundProbe.isSupported(player));
        feetAt(.34, 64.00001, .4001);
        assertFalse(GroundProbe.isSupported(player));
        collisions(List.of(wall));
        feetAt(.34, 64, .4001);
        assertFalse(GroundProbe.isSupported(player));
    }

    @Test void aSideContactCannotHideTheFloorSupportingTheOtherSideOfTheFoot() {
        var side = new BoundingBox(.58, 62, 0, 1, 68, 1);
        var step = new BoundingBox(.15, 63.5, .1, .58, 64, .9);
        collisions(List.of(side, step));
        assertTrue(GroundProbe.isSupported(player));
        feetAt(.2, 64.01, .2);
        assertFalse(GroundProbe.isSupported(player));
        collisions(List.of(side));
        feetAt(.2, 64, .2);
        assertFalse(GroundProbe.isSupported(player));
    }
}
