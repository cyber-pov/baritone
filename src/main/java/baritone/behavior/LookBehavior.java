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
     * The last player rotation. Used to restore the player's angle when using free look.
     *
     * @see Settings#freeLook
     */
    private Rotation prevRotation;

    private final AimProcessor processor;

    private final Deque<Float> smoothYawBuffer;
    private final Deque<Float> smoothPitchBuffer;

    /**
     * The rotation computed once in {@link PlayerUpdateEvent.State#PRE} and reused in
     * {@link #onPlayerRotationMove(RotationMoveEvent)} within the same tick. Reusing the cached value guarantees
     * the angle sent to the server is bit-identical to the angle used by the movement physics, and prevents the
     * velocity model's GCD residual from being consumed twice per tick.
     */
    private Rotation cachedActualRotation;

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

                this.prevRotation = new Rotation(ctx.player().getYRot(), ctx.player().getXRot());
                this.cachedActualRotation = this.processor.peekRotation(this.target.rotation);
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
        this.cachedActualRotation = null;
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
            // Reuse the rotation already computed in PRE so the movement physics uses the exact same angle
            // that was sent to the server. Falling back to a fresh peek would consume the velocity model's
            // GCD residual a second time and desync the movement direction from the server rotation.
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

        // --- Velocity model state (used when Settings#velocity is enabled) ---
        // Angular velocity in mouse pixels per tick, persisted across ticks to give the rotation momentum.
        private float pxVelYaw;
        private float pxVelPitch;
        // Fractional-pixel carry-over so that snapping each applied delta to an integer pixel does not bias
        // the long-run aim away from the target.
        private float yawResidual;
        private float pitchResidual;
        // Ornstein-Uhlenbeck hand-tremor state, in pixels. Unlike independent per-tick noise, this is correlated
        // across ticks (smooth wander) and Gaussian, matching how a real hand trembles — which defeats anti-cheat
        // checks on the distribution and autocorrelation of rotation deltas.
        private float tremorYaw;
        private float tremorPitch;
        // Guard so the velocity integrator advances at most once per game tick even though peekRotation may be
        // called several times per tick (PRE, onPlayerRotationMove, place/break reach checks, simulation forks).
        private boolean advancedThisTick;
        // Reaction-time state. wasSettled records that the aim was resting on its target last tick; reactionTicks
        // counts down a short freeze after a new target is acquired from rest, modelling human reaction latency.
        private boolean wasSettled;
        private int reactionTicks;

        // Hand-characteristic constants, expressed in pixels/degrees and independent of sensitivity. Sensitivity
        // maps these to on-screen degrees, exactly like a real mouse, so the feel scales naturally with sens.
        private static final float VEL_GAIN = 0.45f;   // proportional ease-out gain toward the target
        private static final float VEL_ACCEL_FRAC = 0.35f; // fraction of the ceiling reachable per tick (ease-in)
        private static final float VEL_MAX_DEG = 45.0f; // high safety ceiling (deg/tick); rarely active, never a plateau
        private static final float VEL_PITCH_SCALE = 0.4f; // pitch turns slower than yaw, as for a real player
        private static final float TREMOR_RHO = 0.80f;  // OU correlation: higher = smoother wander across ticks
        private static final float TREMOR_SIGMA = 0.5f; // per-tick Gaussian kick of the tremor, in pixels
        private static final int REACTION_MIN_TICKS = 2;     // ~100ms minimum reaction latency
        private static final int REACTION_MAX_TICKS = 5;     // ~250ms maximum reaction latency
        private static final float REACTION_ACQUIRE_DEG = 10.0f; // only re-acquisitions past this trigger a reaction

        public AbstractAimProcessor(IPlayerContext ctx) {
            this.ctx = ctx;
            this.rand = new ForkableRandom();
        }

        private AbstractAimProcessor(final AbstractAimProcessor source) {
            this.ctx = source.ctx;
            this.rand = source.rand.fork();
            this.randomYawOffset = source.randomYawOffset;
            this.randomPitchOffset = source.randomPitchOffset;
            this.pxVelYaw = source.pxVelYaw;
            this.pxVelPitch = source.pxVelPitch;
            this.yawResidual = source.yawResidual;
            this.pitchResidual = source.pitchResidual;
            this.tremorYaw = source.tremorYaw;
            this.tremorPitch = source.tremorPitch;
            this.wasSettled = source.wasSettled;
            this.reactionTicks = source.reactionTicks;
        }

        @Override
        public final Rotation peekRotation(final Rotation rotation) {
            final Rotation prev = this.getPrevRotation();

            float desiredYaw = rotation.getYaw();
            float desiredPitch = rotation.getPitch();

            // In other words, the target doesn't care about the pitch, so it used playerRotations().getPitch()
            // and it's safe to adjust it to a normal level
            if (desiredPitch == prev.getPitch()) {
                desiredPitch = nudgeToLevel(desiredPitch);
            }

            if (Baritone.settings().velocityLook.value) {
                // The velocity model carries its own micro-variation through the bell-shaped curve, so the
                // randomLooking offsets are intentionally skipped to avoid chasing a jittering target.
                return calculateVelocityRotation(prev, desiredYaw, desiredPitch);
            }

            desiredYaw += this.randomYawOffset;
            desiredPitch += this.randomPitchOffset;

            return new Rotation(
                    this.calculateMouseMove(prev.getYaw(), desiredYaw),
                    this.calculateMouseMove(prev.getPitch(), desiredPitch)
            ).clamp();
        }

        @Override
        public final void tick() {
            // randomLooking
            this.randomYawOffset = (this.rand.nextDouble() - 0.5) * Baritone.settings().randomLooking.value;
            this.randomPitchOffset = (this.rand.nextDouble() - 0.5) * Baritone.settings().randomLooking.value;

            // randomLooking113
            double random = this.rand.nextDouble() - 0.5;
            if (Math.abs(random) < 0.1) {
                random *= 4;
            }
            this.randomYawOffset += random * Baritone.settings().randomLooking113.value;

            // Let the velocity integrator advance again on the next peek of this tick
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

        /**
         * Human-like rotation with a bell-shaped angular velocity, computed entirely in mouse-pixel space.
         * <p>
         * The velocity eases in (acceleration-limited ramp) and eases out (proportional to the remaining
         * distance), so the peak speed emerges from the size of the turn instead of being clipped to a fixed
         * cap. There is therefore no constant-velocity plateau, which is the obvious tell of a low speed cap.
         * Every applied delta is snapped to an integer number of mouse pixels (with the dropped fraction carried
         * forward), so the rotation lands on the same sensitivity-dependent grid as a real player's mouse.
         */
        private Rotation calculateVelocityRotation(Rotation prev, float targetYaw, float targetPitch) {
            final float gcd = mouseToAngle(1); // degrees per mouse pixel for the active sensitivity
            if (gcd <= 0f) {
                return new Rotation(targetYaw, targetPitch).clamp();
            }

            // Remaining distance to the target, in mouse pixels (shortest arc for yaw)
            final float remYawPx = wrapDegrees(targetYaw - prev.getYaw()) / gcd;
            final float remPitchPx = (targetPitch - prev.getPitch()) / gcd;

            // Deadzone: within half a pixel we are already on the closest representable grid point. Rest there
            // cleanly instead of dithering ±1 pixel forever around a target that lies between grid points.
            if (Math.abs(remYawPx) < 0.5f && Math.abs(remPitchPx) < 0.5f) {
                this.pxVelYaw = 0f;
                this.pxVelPitch = 0f;
                this.tremorYaw = 0f;
                this.tremorPitch = 0f;
                this.wasSettled = true;   // resting on target; a later jump counts as a fresh acquisition
                this.reactionTicks = 0;
                return new Rotation(prev.getYaw(), prev.getPitch()).clamp();
            }

            // Advance the velocity integrator once per game tick
            if (!this.advancedThisTick) {
                this.advancedThisTick = true;

                // Reaction time: when the aim was resting and a sizeable new target appears, a human takes a beat
                // to react before the hand starts moving. Gated on wasSettled so it only fires on deliberate
                // re-acquisition from rest (e.g. aiming at the next block to mine) — never mid-path, so it cannot
                // delay a corner turn and make the bot overshoot.
                final float remDeg = Math.max(Math.abs(remYawPx), Math.abs(remPitchPx)) * gcd;
                if (this.wasSettled && remDeg > REACTION_ACQUIRE_DEG) {
                    this.reactionTicks = REACTION_MIN_TICKS
                            + (int) (this.rand.nextDouble() * (REACTION_MAX_TICKS - REACTION_MIN_TICKS + 1));
                }
                this.wasSettled = false;

                if (this.reactionTicks > 0) {
                    this.reactionTicks--;
                    // hold still while reacting: no velocity build-up, no tremor
                    this.pxVelYaw = 0f;
                    this.pxVelPitch = 0f;
                    this.tremorYaw = 0f;
                    this.tremorPitch = 0f;
                    return new Rotation(prev.getYaw(), prev.getPitch()).clamp();
                }

                final float maxPx = VEL_MAX_DEG / gcd;          // safety ceiling, in pixels
                final float accelPx = maxPx * VEL_ACCEL_FRAC;   // per-tick velocity change limit (ease-in)

                // Proportional target velocity (ease-out): no low cap, so the curve stays bell-shaped
                final float wantedYaw = remYawPx * VEL_GAIN;
                final float wantedPitch = remPitchPx * VEL_GAIN * VEL_PITCH_SCALE;

                this.pxVelYaw += clamp(wantedYaw - this.pxVelYaw, -accelPx, accelPx);
                this.pxVelPitch += clamp(wantedPitch - this.pxVelPitch, -accelPx * VEL_PITCH_SCALE, accelPx * VEL_PITCH_SCALE);

                // High safety ceiling only; normal turns peak well below this so no plateau is produced
                this.pxVelYaw = clamp(this.pxVelYaw, -maxPx, maxPx);
                this.pxVelPitch = clamp(this.pxVelPitch, -maxPx * VEL_PITCH_SCALE, maxPx * VEL_PITCH_SCALE);

                // Ornstein-Uhlenbeck hand tremor: correlated Gaussian wander. The proportional control above pulls
                // the aim back toward the target each tick, so this stays bounded instead of drifting off course.
                this.tremorYaw = TREMOR_RHO * this.tremorYaw + (float) this.rand.nextGaussian() * TREMOR_SIGMA;
                this.tremorPitch = TREMOR_RHO * this.tremorPitch + (float) this.rand.nextGaussian() * TREMOR_SIGMA * VEL_PITCH_SCALE;
            }

            // Tremor is folded in before the pixel snap so it lands on the same mouse grid as the rest of the delta
            final float appliedYaw = snapToPixel(this.pxVelYaw + this.tremorYaw, true) * gcd;
            final float appliedPitch = snapToPixel(this.pxVelPitch + this.tremorPitch, false) * gcd;

            return new Rotation(prev.getYaw() + appliedYaw, prev.getPitch() + appliedPitch).clamp();
        }

        /**
         * Rounds a pixel delta to a whole mouse pixel, carrying the dropped fraction forward so the long-run
         * aim is unbiased. Each returned value is therefore a mouse-valid step on the sensitivity grid.
         */
        private float snapToPixel(float px, boolean isYaw) {
            final float desired = px + (isYaw ? this.yawResidual : this.pitchResidual);
            final float snapped = Math.round(desired);
            if (isYaw) {
                this.yawResidual = desired - snapped;
            } else {
                this.pitchResidual = desired - snapped;
            }
            return snapped;
        }

        private static float wrapDegrees(float deg) {
            deg %= 360.0f;
            if (deg >= 180.0f) {
                deg -= 360.0f;
            }
            if (deg < -180.0f) {
                deg += 360.0f;
            }
            return deg;
        }

        private static float clamp(float value, float min, float max) {
            return Math.max(min, Math.min(max, value));
        }

        private float calculateMouseMove(float current, float target) {
            final float delta = target - current;
            final double deltaPx = angleToMouse(delta); // yes, even the mouse movements use double
            return current + mouseToAngle(deltaPx);
        }

        private double angleToMouse(float angleDelta) {
            final float minAngleChange = mouseToAngle(1);
            return Math.round(angleDelta / minAngleChange);
        }

        private float mouseToAngle(double mouseDelta) {
            // casting float literals to double gets us the precise values used by mc
            final double configured = Baritone.settings().rotationSensitivity.value;
            final double sensitivity = configured < 0 ? ctx.minecraft().options.sensitivity().get() : configured;
            final double f = sensitivity * (double) 0.6f + (double) 0.2f;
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
