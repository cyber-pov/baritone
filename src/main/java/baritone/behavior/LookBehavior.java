/*
 * This file is part of Baritone.
 *
 * Baritone is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Baritone is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Baritone.  If not, see <https://www.gnu.org/licenses/>.
 */

package baritone.behavior;

import baritone.Baritone;
import baritone.api.Settings;
import baritone.api.behavior.ILookBehavior;
import baritone.api.behavior.look.IAimProcessor;
import baritone.api.behavior.look.ITickableAimProcessor;
import baritone.api.event.events.*;
import baritone.api.utils.IPlayerContext;
import baritone.api.utils.Rotation;
import baritone.behavior.look.ForkableRandom;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Optional;

public final class LookBehavior extends Behavior implements ILookBehavior {

    /**
     * The current look target, may be {@code null}.
     */
    private Target target;

    /**
     * The rotation known to the server. Returned by {@link #getEffectiveRotation()} for use in {@link IPlayerContext}.
     */
    private Rotation serverRotation;

    /**
     * The actual rotation computed in PRE, reused in onPlayerRotationMove to avoid double residual consumption.
     */
    private Rotation cachedActualRotation;

    /**
     * The aimed rotation from the previous tick. Applied in onTick(IN) so that USE_ITEM packets sent during
     * handleKeybinds() carry the same yaw/pitch as the previous movement packet, preventing BadPacketsJ.
     */
    private Rotation lastAppliedRotation;

    /**
     * The true player rotation saved before onTick(IN) overrides it with lastAppliedRotation.
     * Used in PRE as prevRotation so POST correctly restores the player's original look direction.
     */
    private Rotation preTickOriginalRotation;

    /**
     * The last player rotation. Used to restore the player's angle when using free look.
     *
     * @see Settings#freeLook
     */
    private Rotation prevRotation;

    private final AimProcessor processor;

    private final Deque<Float> smoothYawBuffer;
    private final Deque<Float> smoothPitchBuffer;

    public LookBehavior(Baritone baritone) {
        super(baritone);
        this.processor = new AimProcessor(baritone.getPlayerContext());
        this.smoothYawBuffer = new ArrayDeque<>();
        this.smoothPitchBuffer = new ArrayDeque<>();
    }

    @Override
    public void updateTarget(Rotation rotation, boolean blockInteract) {
        this.target = new Target(rotation, Target.Mode.resolve(ctx, blockInteract));
    }

    @Override
    public IAimProcessor getAimProcessor() {
        return this.processor;
    }

    @Override
    public void onTick(TickEvent event) {
        if (event.getType() == TickEvent.Type.IN) {
            // Apply last tick's aim rotation before handleKeybinds() runs so that USE_ITEM packets
            // sent during handleKeybinds() carry the same rotation as the previous movement packet.
            // freeLook users control their own yRot, so skip for them.
            if (this.lastAppliedRotation != null && !Baritone.settings().freeLook.value) {
                this.preTickOriginalRotation = new Rotation(ctx.player().getYRot(), ctx.player().getXRot());
                ctx.player().setYRot(this.lastAppliedRotation.getYaw());
                ctx.player().setXRot(this.lastAppliedRotation.getPitch());
            } else {
                this.preTickOriginalRotation = null;
            }
            this.lastAppliedRotation = null; // cleared here; PRE will repopulate if navigation is active
            this.processor.tick();
        }
    }

    @Override
    public void onPlayerUpdate(PlayerUpdateEvent event) {

        if (this.target == null) {
            return;
        }

        switch (event.getState()) {
            case PRE: {
                if (this.target.mode == Target.Mode.NONE) {
                    // Just return for PRE, we still want to set target to null on POST
                    return;
                }

                // Use the true original rotation (before onTick may have overridden it)
                this.prevRotation = this.preTickOriginalRotation != null
                        ? this.preTickOriginalRotation
                        : new Rotation(ctx.player().getYRot(), ctx.player().getXRot());
                this.preTickOriginalRotation = null;
                this.cachedActualRotation = this.processor.peekRotation(this.target.rotation);
                this.lastAppliedRotation = this.cachedActualRotation; // persist for next tick's USE_ITEM fix
                ctx.player().setYRot(this.cachedActualRotation.getYaw());
                ctx.player().setXRot(this.cachedActualRotation.getPitch());
                break;
            }
            case POST: {
                // Reset the player's rotations back to their original values
                if (this.prevRotation != null) {
                    this.smoothYawBuffer.addLast(this.target.rotation.getYaw());
                    while (this.smoothYawBuffer.size() > Baritone.settings().smoothLookTicks.value) {
                        this.smoothYawBuffer.removeFirst();
                    }
                    this.smoothPitchBuffer.addLast(this.target.rotation.getPitch());
                    while (this.smoothPitchBuffer.size() > Baritone.settings().smoothLookTicks.value) {
                        this.smoothPitchBuffer.removeFirst();
                    }
                    if (this.target.mode == Target.Mode.SERVER) {
                        ctx.player().setYRot(this.prevRotation.getYaw());
                        ctx.player().setXRot(this.prevRotation.getPitch());
                    } else if (ctx.player().isFallFlying() ? Baritone.settings().elytraSmoothLook.value : Baritone.settings().smoothLook.value) {
                        ctx.player().setYRot((float) this.smoothYawBuffer.stream().mapToDouble(d -> d).average().orElse(this.prevRotation.getYaw()));
                        if (ctx.player().isFallFlying()) {
                            ctx.player().setXRot((float) this.smoothPitchBuffer.stream().mapToDouble(d -> d).average().orElse(this.prevRotation.getPitch()));
                        }
                    }
                    //ctx.player().xRotO = prevRotation.getPitch();
                    //ctx.player().yRotO = prevRotation.getYaw();
                    this.prevRotation = null;
                }
                this.cachedActualRotation = null;
                // The target is done being used for this game tick, so it can be invalidated
                this.target = null;
                break;
            }
            default:
                break;
        }
    }

    @Override
    public void onSendPacket(PacketEvent event) {
        if (!(event.getPacket() instanceof ServerboundMovePlayerPacket)) {
            return;
        }

        final ServerboundMovePlayerPacket packet = (ServerboundMovePlayerPacket) event.getPacket();
        if (packet instanceof ServerboundMovePlayerPacket.Rot || packet instanceof ServerboundMovePlayerPacket.PosRot) {
            this.serverRotation = new Rotation(packet.getYRot(0.0f), packet.getXRot(0.0f));
        }
    }

    @Override
    public void onWorldEvent(WorldEvent event) {
        this.serverRotation = null;
        this.target = null;
        this.lastAppliedRotation = null;
        this.preTickOriginalRotation = null;
    }

    public void pig() {
        if (this.target != null) {
            final Rotation actual = this.processor.peekRotation(this.target.rotation);
            ctx.player().setYRot(actual.getYaw());
        }
    }

    public Optional<Rotation> getEffectiveRotation() {
        if (Baritone.settings().freeLook.value) {
            return Optional.ofNullable(this.serverRotation);
        }
        // If freeLook isn't on, just defer to the player's actual rotations
        return Optional.empty();
    }

    @Override
    public void onPlayerRotationMove(RotationMoveEvent event) {
        if (this.target != null) {
            final Rotation actual = this.cachedActualRotation != null
                    ? this.cachedActualRotation
                    : this.processor.peekRotation(this.target.rotation);
            event.setYaw(actual.getYaw());
            event.setPitch(actual.getPitch());
        }
    }

    private static final class AimProcessor extends AbstractAimProcessor {

        public AimProcessor(final IPlayerContext ctx) {
            super(ctx);
        }

        @Override
        protected Rotation getPrevRotation() {
            // Implementation will use LookBehavior.serverRotation
            return ctx.playerRotations();
        }
    }

    private static abstract class AbstractAimProcessor implements ITickableAimProcessor {

        protected final IPlayerContext ctx;
        private final ForkableRandom rand;
        private double randomYawOffset;
        private double randomPitchOffset;

        // Velocity-based S-curve state (antiCheatCompatibility path)
        private float yawVelocity   = 0f;
        private float pitchVelocity = 0f;
        private float yawResidual   = 0f; // GCD fractional carry-over
        private float pitchResidual = 0f;
        private boolean advancedThisTick = false; // guard: advance velocity only once per tick

        private static final float MAX_SPEED = 40f;   // deg/tick absolute ceiling (never exceed this)
        private static final float NOISE      = 0.03f; // hand-tremor amplitude (deg)

        public AbstractAimProcessor(IPlayerContext ctx) {
            this.ctx = ctx;
            this.rand = new ForkableRandom();
        }

        private AbstractAimProcessor(final AbstractAimProcessor source) {
            this.ctx = source.ctx;
            this.rand = source.rand.fork();
            this.randomYawOffset  = source.randomYawOffset;
            this.randomPitchOffset = source.randomPitchOffset;
            this.yawVelocity   = source.yawVelocity;
            this.pitchVelocity = source.pitchVelocity;
            this.yawResidual   = source.yawResidual;
            this.pitchResidual = source.pitchResidual;
        }

        @Override
        public final Rotation peekRotation(final Rotation rotation) {
            final Rotation prev = this.getPrevRotation();

            float desiredYaw   = rotation.getYaw();
            float desiredPitch = rotation.getPitch();

            // In other words, the target doesn't care about the pitch, so it used playerRotations().getPitch()
            // and it's safe to adjust it to a normal level
            if (desiredPitch == prev.getPitch()) {
                desiredPitch = nudgeToLevel(desiredPitch);
            }

            if (Baritone.settings().antiCheatCompatibility.value) {
                // randomLooking is intentionally skipped — the velocity model's built-in NOISE
                // handles micro-variation; adding randomLooking offsets on top would create a
                // jittery target that the velocity model would try to chase
                return calculateAntiCheatRotation(prev, desiredYaw, desiredPitch);
            }

            desiredYaw   += this.randomYawOffset;
            desiredPitch += this.randomPitchOffset;

            return new Rotation(
                    this.calculateMouseMove(prev.getYaw(),   desiredYaw),
                    this.calculateMouseMove(prev.getPitch(), desiredPitch)
            ).clamp();
        }

        @Override
        public final void tick() {
            // randomLooking (used only when antiCheatCompatibility is off)
            this.randomYawOffset   = (this.rand.nextDouble() - 0.5) * Baritone.settings().randomLooking.value;
            this.randomPitchOffset = (this.rand.nextDouble() - 0.5) * Baritone.settings().randomLooking.value;

            // randomLooking113
            double random = this.rand.nextDouble() - 0.5;
            if (Math.abs(random) < 0.1) {
                random *= 4;
            }
            this.randomYawOffset += random * Baritone.settings().randomLooking113.value;

            // allow velocity to advance again next peek
            this.advancedThisTick = false;
        }

        @Override
        public final void advance(int ticks) {
            for (int i = 0; i < ticks; i++) {
                this.tick();
            }
        }

        @Override
        public Rotation nextRotation(final Rotation rotation) {
            final Rotation actual = this.peekRotation(rotation);
            this.tick();
            return actual;
        }

        @Override
        public final ITickableAimProcessor fork() {
            return new AbstractAimProcessor(this) {

                private Rotation prev = AbstractAimProcessor.this.getPrevRotation();

                @Override
                public Rotation nextRotation(final Rotation rotation) {
                    return (this.prev = super.nextRotation(rotation));
                }

                @Override
                protected Rotation getPrevRotation() {
                    return this.prev;
                }
            };
        }

        protected abstract Rotation getPrevRotation();

        /**
         * Velocity-based S-curve rotation matching the human-data model from RotationManager.
         * Velocity ramps up (ease-in) then decelerates near target (ease-out), producing a
         * natural S-curve. GCD snapping ensures every applied delta is a mouse-valid angle.
         * Anti-duplicate-look prevents back-to-back identical packets (Grim AimDuplicateLook).
         */
        private Rotation calculateAntiCheatRotation(Rotation prev, float targetYaw, float targetPitch) {
            float dy = wrapDeg(targetYaw   - prev.getYaw());
            float dp =          targetPitch - prev.getPitch();

            // Advance velocity state once per game tick
            if (!this.advancedThisTick) {
                this.advancedThisTick = true;

                float cap   = (float) Math.min(MAX_SPEED, Baritone.settings().maxRotationSpeed.value);
                float accel = (float) ((1.0 - Baritone.settings().velocitySmoothing.value) * cap);

                // Proportional target velocities (what a pure lerp would want this tick)
                float wantedYaw   = clamp(dy * 0.45f,         -cap,        cap);
                float wantedPitch = clamp(dp * 0.45f * 0.4f,  -cap * 0.4f, cap * 0.4f);

                // S-curve: velocity approaches wanted, limited by accel per tick
                this.yawVelocity   = clamp(this.yawVelocity   + clamp(wantedYaw   - this.yawVelocity,   -accel,        accel),        -cap,        cap);
                this.pitchVelocity = clamp(this.pitchVelocity + clamp(wantedPitch - this.pitchVelocity, -accel * 0.4f, accel * 0.4f), -cap * 0.4f, cap * 0.4f);

                // Micro-noise simulates hand tremor; applied every tick including after alignment
                if (NOISE > 0f) {
                    this.yawVelocity   += (float) (this.rand.nextDouble() * 2.0 - 1.0) * NOISE;
                    this.pitchVelocity += (float) (this.rand.nextDouble() * 2.0 - 1.0) * NOISE * 0.4f;
                }
            }

            // GCD snapping: each applied delta must be a mouse-valid angle step.
            // Residuals carry the dropped fraction forward so long-run aim is unchanged.
            float gcd = mouseToAngle(1);
            float appliedYaw   = snapToGcd(this.yawVelocity,   gcd, true);
            float appliedPitch = snapToGcd(this.pitchVelocity, gcd, false);

            // Anti-duplicate-look: two bit-identical (yaw,pitch) packets back-to-back is the
            // signature Grim's AimDuplicateLook keys on. Force one mouse-valid step on a random
            // axis and fold it into the residual so the next tick walks it back.
            if (appliedYaw == 0f && appliedPitch == 0f) {
                float step = gcd > 0f ? gcd : 0.01f;
                float dir = this.rand.nextDouble() > 0.5 ? step : -step;
                if (this.rand.nextDouble() > 0.5) { appliedYaw   = dir; this.yawResidual   -= dir; }
                else                               { appliedPitch = dir; this.pitchResidual -= dir; }
            }

            return new Rotation(prev.getYaw() + appliedYaw, prev.getPitch() + appliedPitch).clamp();
        }

        private float snapToGcd(float delta, float gcd, boolean isYaw) {
            if (gcd <= 0f) return delta;
            float residual = isYaw ? this.yawResidual : this.pitchResidual;
            float desired  = delta + residual;
            float snapped  = Math.round(desired / gcd) * gcd;
            if (isYaw) this.yawResidual   = desired - snapped;
            else       this.pitchResidual = desired - snapped;
            return snapped;
        }

        private static float wrapDeg(float v) {
            v %= 360f;
            if (v >= 180f)  v -= 360f;
            if (v < -180f)  v += 360f;
            return v;
        }

        private static float clamp(float v, float min, float max) {
            return Math.max(min, Math.min(max, v));
        }

        /**
         * Nudges the player's pitch to a regular level. (Between {@code -20} and {@code 10}, increments are by {@code 1})
         */
        private float nudgeToLevel(float pitch) {
            if (pitch < -20) {
                return pitch + 1;
            } else if (pitch > 10) {
                return pitch - 1;
            }
            return pitch;
        }

        private float calculateMouseMove(float current, float target) {
            final float delta = target - current;
            final double deltaPx = angleToMouse(delta);
            return current + mouseToAngle(deltaPx);
        }

        private double angleToMouse(float angleDelta) {
            final float minAngleChange = mouseToAngle(1);
            return Math.round(angleDelta / minAngleChange);
        }

        private float mouseToAngle(double mouseDelta) {
            // casting float literals to double gets us the precise values used by mc
            final double f = ctx.minecraft().options.sensitivity().get() * (double) 0.6f + (double) 0.2f;
            return (float) (mouseDelta * f * f * f * 8.0d) * 0.15f; // yes, one double and one float scaling factor
        }
    }

    private static class Target {

        public final Rotation rotation;
        public final Mode mode;

        public Target(Rotation rotation, Mode mode) {
            this.rotation = rotation;
            this.mode = mode;
        }

        enum Mode {
            /**
             * Rotation will be set client-side and is visual to the player
             */
            CLIENT,

            /**
             * Rotation will be set server-side and is silent to the player
             */
            SERVER,

            /**
             * Rotation will remain unaffected on both the client and server
             */
            NONE;

            static Mode resolve(IPlayerContext ctx, boolean blockInteract) {
                final Settings settings = Baritone.settings();
                final boolean antiCheat = settings.antiCheatCompatibility.value;
                final boolean blockFreeLook = settings.blockFreeLook.value;

                if (ctx.player().isFallFlying()) {
                    // always need to set angles while flying
                    return settings.elytraFreeLook.value ? SERVER : CLIENT;
                } else if (settings.freeLook.value) {
                    // Regardless of if antiCheatCompatibility is enabled, if a blockInteract is requested then the player
                    // rotation needs to be set somehow, otherwise Baritone will halt since objectMouseOver() will just be
                    // whatever the player is mousing over visually. Let's just settle for setting it silently.
                    if (blockInteract) {
                        return blockFreeLook ? SERVER : CLIENT;
                    }
                    return antiCheat ? SERVER : NONE;
                }

                // all freeLook settings are disabled so set the angles
                return CLIENT;
            }
        }
    }
}
