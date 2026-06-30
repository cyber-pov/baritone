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

package baritone.utils.player;

import baritone.Baritone;
import baritone.api.cache.IWorldData;
import baritone.api.utils.*;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.HitResult;

/**
 * Implementation of {@link IPlayerContext} that provides information about the primary player.
 *
 * @author Brady
 * @since 11/12/2018
 */
public final class BaritonePlayerContext implements IPlayerContext {

    private final Baritone baritone;
    private final Minecraft mc;
    private final IPlayerController playerController;

    public BaritonePlayerContext(Baritone baritone, Minecraft mc) {
        this.baritone = baritone;
        this.mc = mc;
        this.playerController = new BaritonePlayerController(mc);
    }

    @Override
    public Minecraft minecraft() {
        return this.mc;
    }

    @Override
    public LocalPlayer player() {
        return this.mc.player;
    }

    @Override
    public IPlayerController playerController() {
        return this.playerController;
    }

    @Override
    public Level world() {
        return this.mc.level;
    }

    @Override
    public IWorldData worldData() {
        return this.baritone.getWorldProvider().getCurrentWorld();
    }

    @Override
    public BetterBlockPos viewerPos() {
        final Entity entity = this.mc.getCameraEntity();
        return entity == null ? this.playerFeet() : BetterBlockPos.from(entity.blockPosition());
    }

    @Override
    public Rotation playerRotations() {
        return this.baritone.getLookBehavior().getEffectiveRotation().orElseGet(IPlayerContext.super::playerRotations);
    }

    @Override
    public HitResult objectMouseOver() {
        // When the bot controls the client view (freeLook off), defer to vanilla's own crosshair result so that
        // our interaction decisions match exactly what the client will actually send. Baritone's ray trace runs a
        // tick ahead of the rendered crosshair, so gating a click on it can fire before vanilla's crosshair has
        // reached the block — vanilla then sends an air-use USE_ITEM packet (which Grim flags as BadPacketsJ)
        // instead of USE_ITEM_ON. Under freeLook the client view is the player's manual look rather than the bot's
        // aim, so there we must fall back to ray tracing from the (silent) server rotation.
        // Also require the camera to still be attached to the player (see cameraAttachedToPlayer): mods like
        // Freecam detach the view, so mc.hitResult would then be traced from the free camera rather than the
        // player's eyes and would no longer line up with the block the bot is targeting.
        if (!Baritone.settings().freeLook.value && this.mc.hitResult != null && cameraAttachedToPlayer()) {
            return this.mc.hitResult;
        }
        return RayTraceUtils.rayTraceTowards(player(), playerRotations(), playerController().getBlockReachDistance());
    }

    /**
     * Whether vanilla's {@link Minecraft#hitResult} can be trusted to reflect the player's own first-person line of
     * sight. A Freecam that swaps the camera entity is caught by the entity check. Meteor's Freecam instead keeps
     * the player as the camera entity but recomputes the crosshair from the free camera and forces the camera into
     * detached (third-person) mode, so a detached camera means mc.hitResult no longer matches the player's eyes and
     * we fall back to ray tracing from the player. Normal third person is also detached, but there the pick stays
     * player based and our fallback ray trace is equally correct, so distrusting it there is harmless.
     */
    private boolean cameraAttachedToPlayer() {
        if (this.mc.getCameraEntity() != this.mc.player) {
            return false;
        }
        final Camera camera = this.mc.gameRenderer.getMainCamera();
        return camera == null || !camera.isDetached();
    }
}
