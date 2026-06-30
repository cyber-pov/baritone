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

package baritone.process;

import baritone.Baritone;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.behavior.AutoEatBehavior;
import baritone.utils.BaritoneProcessHelper;

/**
 * Temporarily pauses pathing while {@link AutoEatBehavior} is eating, so the bot stands still to eat (keeping its
 * current path) instead of trying to walk and eat at the same time.
 */
public class AutoEatProcess extends BaritoneProcessHelper {

    public AutoEatProcess(Baritone baritone) {
        super(baritone);
    }

    @Override
    public boolean isActive() {
        return ctx.player() != null && ctx.world() != null;
    }

    @Override
    public PathingCommand onTick(boolean calcFailed, boolean isSafeToCancel) {
        if (AutoEatBehavior.pausePathing) {
            return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
        }
        return new PathingCommand(null, PathingCommandType.DEFER);
    }

    @Override
    public void onLostControl() {

    }

    @Override
    public String displayName0() {
        return "auto eat pauser";
    }

    @Override
    public double priority() {
        return 5.2; // slightly higher than the inventory pauser so eating wins
    }

    @Override
    public boolean isTemporary() {
        return true;
    }
}
