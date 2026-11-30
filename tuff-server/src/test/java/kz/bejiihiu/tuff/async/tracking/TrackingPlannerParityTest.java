package kz.bejiihiu.tuff.async.tracking;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import kz.bejiihiu.tuff.parity.Seeded;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.world.entity.PositionPath;
import net.minecraft.world.entity.PositionStep;
import net.minecraft.world.phys.Vec3;
import org.bukkit.support.environment.AllFeatures;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The planner against a literal copy of vanilla's send block.
 *
 * <p>The pipeline gate compares the offloaded path with the region's own path, and both of them call
 * {@link TrackingPlanner}. That proves the pipeline - order, drops, retries, the dirty clear - and it
 * proves nothing about whether the planner still says what vanilla says. This gate closes that hole from
 * the other side: {@link VanillaSendBlock} is a second transcription of the same method, written in a
 * different shape from the vanilla text, and every field of the plan has to match it on ten thousand
 * seeded states. Editing the planner alone now fails here.
 *
 * <p>What it still cannot prove is that the copy is vanilla - only that two independent readings of
 * vanilla's block agree. A live {@code ServerEntity} in the same JVM would be the real gate and is not
 * reachable without a level; the report says so.
 */
@AllFeatures
@DisplayName("tracking planner vs vanilla block")
class TrackingPlannerParityTest {

    private static final long SEED = 20261130L;

    private static final int CASES = 10_000;

    @Test
    @DisplayName("ten thousand states produce the packets vanilla's block produces")
    void thePlannerEqualsTheVanillaBlock() {
        final Seeded seeded = Seeded.of(SEED);
        int withMove = 0;
        int absolute = 0;
        int withData = 0;
        int withHead = 0;
        int withBundle = 0;
        int withNothing = 0;
        for (int index = 0; index < CASES; index++) {
            final TrackingInput input = generate(seeded.fork(index), index);
            final TrackingUpdate planner = TrackingPlanner.plan(input);
            final TrackingUpdate vanilla = VanillaSendBlock.plan(input);

            assertEquals(describe(vanilla), describe(planner), "case " + index + " (seed " + input.capturedTick()
                + "): the planner and vanilla's block disagree");
            assertEquals(vanilla.sentDirty(), planner.sentDirty(), "case " + index + ": the values to clear");
            assertEquals(vanilla.next(), planner.next(), "case " + index + ": the state to adopt");

            for (final TrackingUpdate.Delivery delivery : planner.packets()) {
                final String rendered = TrackingField.render(input.entityId(), delivery.packet());
                if (rendered.contains(" pos ") || rendered.contains(" posrot ") || rendered.contains(" rot ")) {
                    withMove++;
                }
                if (rendered.contains(" sync ")) {
                    absolute++;
                }
                if (rendered.contains(" data[")) {
                    withData++;
                }
                if (rendered.contains(" head ")) {
                    withHead++;
                }
                if (rendered.contains(" bundle[")) {
                    withBundle++;
                }
            }
            if (planner.packets().isEmpty()) {
                withNothing++;
            }
        }
        assertTrue(withMove > 500, "the gate must reach relative movement, got " + withMove);
        assertTrue(absolute > 100, "the gate must reach absolute syncs, got " + absolute);
        assertTrue(withData > 500, "the gate must reach synched data, got " + withData);
        assertTrue(withHead > 500, "the gate must reach head rotations, got " + withHead);
        assertTrue(withBundle > 100, "the gate must reach the projectile bundle, got " + withBundle);
        assertTrue(withNothing > 100, "the gate must reach ticks with nothing due, got " + withNothing);
        System.out.println(String.format(Locale.ROOT,
            "[tuff-tracking] vanilla parity: %d states, %d move(s), %d absolute, %d data, %d head, "
                + "%d bundle(s), %d silent, 0 difference(s)",
            CASES, withMove, absolute, withData, withHead, withBundle, withNothing));
    }

    /**
     * Renders a plan the way the parity gate compares it: packet by packet, in order, with the fields.
     *
     * @param update a plan
     * @return the rendering
     */
    private static List<String> describe(final TrackingUpdate update) {
        final List<String> lines = new ArrayList<>(update.packets().size());
        for (final TrackingUpdate.Delivery delivery : update.packets()) {
            lines.add(TrackingField.render(update.entityId(), delivery.packet()) + (delivery.self() ? " self" : ""));
        }
        return lines;
    }

    /**
     * Builds one capture with the shapes the block branches on.
     *
     * @param seeded deterministic random of the case
     * @param index  case index, so the two runs of a case are identical
     * @return the capture
     */
    private static TrackingInput generate(final Seeded seeded, final int index) {
        final Vec3 base = new Vec3(seeded.nextInt(400) - 200, seeded.nextInt(64) + 32, seeded.nextInt(400) - 200);
        final Vec3 position = seeded.chance(15)
            ? base.add(seeded.nextInt(400) - 200, seeded.nextInt(64) - 32, seeded.nextInt(400) - 200)
            : base.add((seeded.nextInt(5) - 2) * 0.25D, 0.0D, (seeded.nextInt(5) - 2) * 0.25D);
        final PositionPath path = seeded.chance(40)
            ? PositionPath.stepped(List.of(
                new PositionStep(position.add(0.25D, 0.0D, 0.0D), 1),
                new PositionStep(position, 3)))
            : PositionPath.of(position);
        final List<SynchedEntityData.DirtyValue> dirty = seeded.chance(40)
            ? List.of(
                new SynchedEntityData.DirtyValue(
                    new SynchedEntityData.DataValue<>(2, EntityDataSerializers.INT, seeded.nextInt(20)), index),
                new SynchedEntityData.DirtyValue(
                    new SynchedEntityData.DataValue<>(1, EntityDataSerializers.STRING, "v" + seeded.nextInt(9)), index))
            : null;
        final boolean itemEntity = seeded.chance(10);
        return new TrackingInput(
            40L,
            7,
            0L,
            seeded.nextInt(120),
            seeded.chance(70),
            seeded.chance(3),
            seeded.chance(30),
            position,
            seeded.nextInt(360) - 180,
            seeded.nextInt(180) - 90,
            seeded.nextInt(360) - 180,
            seeded.chance(70),
            path,
            new Vec3(seeded.nextInt(20) - 10, seeded.nextInt(20) - 10, seeded.nextInt(20) - 10).scale(0.01D),
            dirty,
            seeded.chance(50),
            seeded.chance(5),
            seeded.chance(5),
            seeded.nextInt(100) / 100.0D,
            seeded.chance(10),
            itemEntity,
            itemEntity && seeded.chance(50),
            itemEntity && seeded.chance(50),
            seeded.chance(2),
            new TrackingInput.Previous(
                (byte) (seeded.nextInt(256) - 128),
                (byte) (seeded.nextInt(256) - 128),
                (byte) (seeded.nextInt(256) - 128),
                new Vec3(seeded.nextInt(20) - 10, seeded.nextInt(20) - 10, seeded.nextInt(20) - 10).scale(0.01D),
                base,
                seeded.nextInt(500) > 495 ? 401 + seeded.nextInt(10) : seeded.nextInt(40),
                seeded.chance(4),
                seeded.chance(80)
            )
        );
    }
}
