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
import baritone.api.BaritoneAPI;
import baritone.api.event.events.TickEvent;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.Random;
import java.util.Set;

/**
 * Automatically eats food from the hotbar when the player gets hungry. The actual consumption is left entirely to
 * Minecraft: this behavior only selects a food slot and signals {@code MixinMinecraft} to hold the vanilla use key,
 * so the eat goes through the client's own item-use path (correct packets, eat duration and consumption).
 */
public final class AutoEatBehavior extends Behavior {

    /**
     * Read by {@code MixinMinecraft#handleKeybinds} to hold the vanilla use key down while we are eating.
     */
    public static volatile boolean holdUseKey = false;

    /**
     * Read by {@code AutoEatProcess} to pause pathing (stand still, keep the path) while we are eating.
     */
    public static volatile boolean pausePathing = false;

    /**
     * Foods that are harmful (give bad effects) or too valuable to auto-consume.
     */
    private static final Set<Item> BLACKLIST = Set.of(
            Items.ROTTEN_FLESH, Items.SPIDER_EYE, Items.POISONOUS_POTATO, Items.PUFFERFISH,
            Items.CHICKEN, Items.CHORUS_FRUIT, Items.SUSPICIOUS_STEW,
            Items.GOLDEN_APPLE, Items.ENCHANTED_GOLDEN_APPLE
    );

    private final Random rand = new Random();
    private boolean eating;
    private int savedSlot = -1;
    private int delayTicks;     // 200-600ms after the slot is selected, before the first bite
    private int noticeTicks;    // delay between the food bar dropping below the trigger and us reacting
    private int triggerThreshold; // randomised hunger level (re-rolled per episode) at which we decide to eat; 0 = unset

    public AutoEatBehavior(Baritone baritone) {
        super(baritone);
    }

    @Override
    public void onTick(TickEvent event) {
        if (event.getType() == TickEvent.Type.OUT) {
            return;
        }
        // Only the primary (local player) bot may drive the client's eating.
        if (this.baritone != BaritoneAPI.getProvider().getPrimaryBaritone()) {
            return;
        }
        holdUseKey = false;
        pausePathing = false;

        if (!Baritone.settings().autoEat.value) {
            stopEating();
            return;
        }
        final LocalPlayer p = ctx.player();
        if (p == null) {
            stopEating();
            return;
        }
        // Don't touch the hotbar while a container/inventory screen is open.
        if (p.containerMenu != p.inventoryMenu) {
            stopEating();
            return;
        }

        final Inventory inv = p.getInventory();
        final int level = p.getFoodData().getFoodLevel();

        // --- Already in an eating session: keep going until full ---
        if (this.eating) {
            if (level >= 20) {
                stopEating();
                return;
            }
            final int slot = bestFoodHotbarSlot(p);
            if (slot < 0) {
                stopEating();
                return;
            }
            pausePathing = true; // stand still (keeping the path) while eating
            if (inv.getSelectedSlot() != slot) {
                inv.setSelectedSlot(slot);
            }
            if (this.delayTicks > 0) {
                this.delayTicks--;
                holdUseKey = false; // still raising the food, not eating yet
                return;
            }
            holdUseKey = true;
            return;
        }

        // --- We noticed hunger and are waiting a beat before reacting ---
        if (this.noticeTicks > 0) {
            this.noticeTicks--;
            if (level > this.triggerThreshold) {
                resetPending(); // recovered (e.g. ate manually) before we acted
                return;
            }
            if (this.noticeTicks == 0) {
                final int slot = bestFoodHotbarSlot(p);
                if (slot < 0) {
                    resetPending();
                    return;
                }
                // Start the eating session: switch to the food and wait 200-600ms before the first bite.
                this.savedSlot = inv.getSelectedSlot();
                this.eating = true;
                this.delayTicks = 4 + this.rand.nextInt(9);
                inv.setSelectedSlot(slot);
            }
            return;
        }

        // Only begin an eating episode while Baritone is actually pathing (e.g. mining), if configured so.
        // The ongoing session above is never gated on this, because eating itself pauses pathing.
        if (Baritone.settings().autoEatOnlyWhilePathing.value && !this.baritone.getPathingBehavior().isPathing()) {
            return;
        }

        // --- Idle: decide a (randomised, re-rolled) trigger level and watch for the bar to drop past it ---
        if (this.triggerThreshold <= 0) {
            final int base = Baritone.settings().autoEatThreshold.value;
            this.triggerThreshold = Math.max(1, base - this.rand.nextInt(4)); // e.g. base 16 -> 13..16
        }
        if (level <= this.triggerThreshold && bestFoodHotbarSlot(p) >= 0) {
            // Don't react the instant the bar ticks down; take 0.5-2.0s to "notice".
            this.noticeTicks = 10 + this.rand.nextInt(31);
        }
    }

    private void resetPending() {
        this.noticeTicks = 0;
        this.triggerThreshold = 0; // re-roll next episode
        holdUseKey = false;
    }

    private void stopEating() {
        holdUseKey = false;
        this.noticeTicks = 0;
        this.triggerThreshold = 0;
        if (!this.eating) {
            return;
        }
        this.eating = false;
        this.delayTicks = 0;
        final LocalPlayer p = ctx.player();
        // Restore the slot the bot was holding before it started eating.
        if (p != null && this.savedSlot >= 0 && this.savedSlot < 9 && p.getInventory().getSelectedSlot() != this.savedSlot) {
            p.getInventory().setSelectedSlot(this.savedSlot);
        }
        this.savedSlot = -1;
    }

    private static int bestFoodHotbarSlot(LocalPlayer p) {
        int best = -1;
        int bestNutrition = -1;
        for (int i = 0; i < 9; i++) {
            final ItemStack stack = p.getInventory().getItem(i);
            if (stack.isEmpty() || BLACKLIST.contains(stack.getItem())) {
                continue;
            }
            final FoodProperties food = stack.get(DataComponents.FOOD);
            if (food == null) {
                continue;
            }
            if (food.nutrition() > bestNutrition) {
                bestNutrition = food.nutrition();
                best = i;
            }
        }
        return best;
    }
}
