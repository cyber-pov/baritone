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

package baritone.utils;

import baritone.api.BaritoneAPI;
import baritone.api.event.events.RenderEvent;
import baritone.api.pathing.goals.*;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.IPlayerContext;
import baritone.api.utils.interfaces.IGoalRenderPos;
import baritone.behavior.PathingBehavior;
import baritone.pathing.path.PathExecutor;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;

import java.awt.*;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

/**
 * @author Brady
 * @since 8/9/2018
 */
public final class PathRenderer implements IRenderer {

    private PathRenderer() {}

    public static double posX() {
        return renderManager.renderPosX();
    }

    public static double posY() {
        return renderManager.renderPosY();
    }

    public static double posZ() {
        return renderManager.renderPosZ();
    }

    public static void render(RenderEvent event, PathingBehavior behavior) {
        final IPlayerContext ctx = behavior.ctx;
        if (ctx.world() == null) {
            return;
        }
        if (ctx.minecraft().screen instanceof GuiClick) {
            ((GuiClick) ctx.minecraft().screen).onRender(event.getModelViewStack(), event.getProjectionMatrix());
        }

        final float partialTicks = event.getPartialTicks();
        final Goal goal = behavior.getGoal();

        final DimensionType thisPlayerDimension = ctx.world().dimensionType();
        final DimensionType currentRenderViewDimension = BaritoneAPI.getProvider().getPrimaryBaritone().getPlayerContext().world().dimensionType();

        if (thisPlayerDimension != currentRenderViewDimension) {
            // this is a path for a bot in a different dimension, don't render it
            return;
        }

        if (goal != null && settings.renderGoal.value) {
            drawGoal(event.getModelViewStack(), ctx, goal, partialTicks, settings.colorGoalBox.value);
        }

        if (!settings.renderPath.value) {
            return;
        }

        PathExecutor current = behavior.getCurrent(); // this should prevent most race conditions?
        PathExecutor next = behavior.getNext(); // like, now it's not possible for current!=null to be true, then suddenly false because of another thread
        if (current != null && settings.renderSelectionBoxes.value) {
            drawManySelectionBoxes(event.getModelViewStack(), ctx.player(), current.toBreak(), settings.colorBlocksToBreak.value);
            drawManySelectionBoxes(event.getModelViewStack(), ctx.player(), current.toPlace(), settings.colorBlocksToPlace.value);
            drawManySelectionBoxes(event.getModelViewStack(), ctx.player(), current.toWalkInto(), settings.colorBlocksToWalkInto.value);
        }

        //drawManySelectionBoxes(player, Collections.singletonList(behavior.pathStart()), partialTicks, Color.WHITE);

        // Render the current path, if there is one
        if (current != null && current.getPath() != null) {
            int renderBegin = Math.max(current.getPosition() - 3, 0);
            drawPath(event.getModelViewStack(), current.getPath().positions(), renderBegin, settings.colorCurrentPath.value, settings.fadePath.value, 10, 20);
        }

        if (next != null && next.getPath() != null) {
            drawPath(event.getModelViewStack(), next.getPath().positions(), 0, settings.colorNextPath.value, settings.fadePath.value, 10, 20);
        }

        // If there is a path calculation currently running, render the path calculation process
        behavior.getInProgress().ifPresent(currentlyRunning -> {
            currentlyRunning.bestPathSoFar().ifPresent(p -> {
                drawPath(event.getModelViewStack(), p.positions(), 0, settings.colorBestPathSoFar.value, settings.fadePath.value, 10, 20);
            });

            currentlyRunning.pathToMostRecentNodeConsidered().ifPresent(mr -> {
                drawPath(event.getModelViewStack(), mr.positions(), 0, settings.colorMostRecentConsidered.value, settings.fadePath.value, 10, 20);
                drawManySelectionBoxes(event.getModelViewStack(), ctx.player(), Collections.singletonList(mr.getDest()), settings.colorMostRecentConsidered.value);
            });
        });
    }

    public static void drawPath(PoseStack stack, List<BetterBlockPos> positions, int startIndex, Color color, boolean fadeOut, int fadeStart0, int fadeEnd0) {
        drawPath(stack, positions, startIndex, color, fadeOut, fadeStart0, fadeEnd0, 0.5D);
    }

    public static void drawPath(PoseStack stack, List<BetterBlockPos> positions, int startIndex, Color color, boolean fadeOut, int fadeStart0, int fadeEnd0, double offset) {
        if (settings.renderPathRibbon.value) {
            drawPathRibbon(stack, positions, startIndex, color, fadeOut, fadeStart0, fadeEnd0, offset);
            return;
        }
        boolean ignoreDepth = settings.renderPathIgnoreDepth.value;
        float lineWidth = settings.pathRenderLineWidthPixels.value;
        int fadeStart = fadeStart0 + startIndex;
        int fadeEnd = fadeEnd0 + startIndex;

        // Pass 1: outer glow (wide + transparent)
        BufferBuilder glowBB = IRenderer.startLines(color, 0.15f);
        for (int i = startIndex, next; i < positions.size() - 1; i = next) {
            BetterBlockPos start = positions.get(i);
            BetterBlockPos end = positions.get(next = i + 1);
            int dirX = end.x - start.x, dirY = end.y - start.y, dirZ = end.z - start.z;
            while (next + 1 < positions.size() && (!fadeOut || next + 1 < fadeStart) &&
                    dirX == positions.get(next + 1).x - end.x &&
                    dirY == positions.get(next + 1).y - end.y &&
                    dirZ == positions.get(next + 1).z - end.z) {
                end = positions.get(++next);
            }
            if (fadeOut && i > fadeEnd) break;
            emitPathLine(glowBB, stack, start.x, start.y, start.z, end.x, end.y, end.z, offset, lineWidth * 2.5f);
        }
        IRenderer.endLines(glowBB, ignoreDepth);

        // Pass 2: core line
        BufferBuilder coreBB = IRenderer.startLines(color, 0.75f);
        for (int i = startIndex, next; i < positions.size() - 1; i = next) {
            BetterBlockPos start = positions.get(i);
            BetterBlockPos end = positions.get(next = i + 1);
            int dirX = end.x - start.x, dirY = end.y - start.y, dirZ = end.z - start.z;
            while (next + 1 < positions.size() && (!fadeOut || next + 1 < fadeStart) &&
                    dirX == positions.get(next + 1).x - end.x &&
                    dirY == positions.get(next + 1).y - end.y &&
                    dirZ == positions.get(next + 1).z - end.z) {
                end = positions.get(++next);
            }
            if (fadeOut) {
                float alpha;
                if (i <= fadeStart) {
                    alpha = 0.75F;
                } else {
                    if (i > fadeEnd) break;
                    alpha = 0.75F * (1.0F - (float) (i - fadeStart) / (float) (fadeEnd - fadeStart));
                }
                IRenderer.glColor(color, alpha);
            }
            emitPathLine(coreBB, stack, start.x, start.y, start.z, end.x, end.y, end.z, offset, lineWidth);
        }
        IRenderer.endLines(coreBB, ignoreDepth);
    }

    private static void emitPathLine(BufferBuilder bufferBuilder, PoseStack stack, double x1, double y1, double z1, double x2, double y2, double z2, double offset, float lineWidth) {
        final double extraOffset = offset + 0.03D;
        double vpX = posX(), vpY = posY(), vpZ = posZ();
        boolean renderPathAsFrickinThingy = !settings.renderPathAsLine.value;

        IRenderer.emitLine(bufferBuilder, stack,
                x1 + offset - vpX, y1 + offset - vpY, z1 + offset - vpZ,
                x2 + offset - vpX, y2 + offset - vpY, z2 + offset - vpZ,
                lineWidth
        );
        if (renderPathAsFrickinThingy) {
            IRenderer.emitLine(bufferBuilder, stack,
                    x2 + offset - vpX, y2 + offset - vpY, z2 + offset - vpZ,
                    x2 + offset - vpX, y2 + extraOffset - vpY, z2 + offset - vpZ,
                    lineWidth
            );
            IRenderer.emitLine(bufferBuilder, stack,
                    x2 + offset - vpX, y2 + extraOffset - vpY, z2 + offset - vpZ,
                    x1 + offset - vpX, y1 + extraOffset - vpY, z1 + offset - vpZ,
                    lineWidth
            );
            IRenderer.emitLine(bufferBuilder, stack,
                    x1 + offset - vpX, y1 + extraOffset - vpY, z1 + offset - vpZ,
                    x1 + offset - vpX, y1 + offset - vpY, z1 + offset - vpZ,
                    lineWidth
            );
        }
    }

    /**
     * Renders the path as a soft glowing ribbon: a flat horizontal band of light lying along the path, with a bright
     * core fading out to transparent edges. Drawn as two passes (a wide faint halo and a narrower brighter core) of
     * vertex-coloured quads so that the edges dissolve softly rather than ending in a hard line.
     */
    private static void drawPathRibbon(PoseStack stack, List<BetterBlockPos> positions, int startIndex, Color color, boolean fadeOut, int fadeStart0, int fadeEnd0, double offset) {
        boolean ignoreDepth = settings.renderPathIgnoreDepth.value;
        int fadeStart = fadeStart0 + startIndex;
        int fadeEnd = fadeEnd0 + startIndex;
        double vpX = posX(), vpY = posY(), vpZ = posZ();
        float[] rgb = color.getColorComponents(null);
        double fullWidth = settings.pathRibbonWidth.value;
        double glowHW = fullWidth * 0.5D;
        double coreHW = fullWidth * 0.22D;

        // Halo pass: wide, faint, fully transparent edges.
        BufferBuilder glowBB = IRenderer.startFilled(color, 1.0f);
        for (int i = startIndex; i < positions.size() - 1; i++) {
            if (fadeOut && i > fadeEnd) {
                break;
            }
            float fade = ribbonFade(fadeOut, i, fadeStart, fadeEnd);
            emitRibbonSegment(glowBB, stack, positions.get(i), positions.get(i + 1), offset, vpX, vpY, vpZ, rgb, glowHW, 0.16f * fade, 0.0f);
        }
        IRenderer.endFilled(glowBB, ignoreDepth);

        // Core pass: narrower, brighter, edges stay slightly lit.
        BufferBuilder coreBB = IRenderer.startFilled(color, 1.0f);
        for (int i = startIndex; i < positions.size() - 1; i++) {
            if (fadeOut && i > fadeEnd) {
                break;
            }
            float fade = ribbonFade(fadeOut, i, fadeStart, fadeEnd);
            emitRibbonSegment(coreBB, stack, positions.get(i), positions.get(i + 1), offset, vpX, vpY, vpZ, rgb, coreHW, 0.55f * fade, 0.18f * fade);
        }
        IRenderer.endFilled(coreBB, ignoreDepth);
    }

    private static float ribbonFade(boolean fadeOut, int i, int fadeStart, int fadeEnd) {
        if (!fadeOut || i <= fadeStart) {
            return 1.0f;
        }
        return 1.0f - (float) (i - fadeStart) / (float) (fadeEnd - fadeStart);
    }

    private static void emitRibbonSegment(BufferBuilder bb, PoseStack stack, BetterBlockPos a, BetterBlockPos b, double offset, double vpX, double vpY, double vpZ, float[] rgb, double hw, float centerA, float edgeA) {
        double x1 = a.x + offset - vpX, y1 = a.y + offset - vpY, z1 = a.z + offset - vpZ;
        double x2 = b.x + offset - vpX, y2 = b.y + offset - vpY, z2 = b.z + offset - vpZ;
        double dx = x2 - x1, dz = z2 - z1;
        double hlen = Math.sqrt(dx * dx + dz * dz);
        double px, pz;
        if (hlen < 1e-4) {
            // (near-)vertical segment: no horizontal direction, lay the band out along X so it stays visible
            px = hw;
            pz = 0.0;
        } else {
            px = -dz / hlen * hw;
            pz = dx / hlen * hw;
        }
        // left half: transparent outer edge -> bright centre line
        emitRibbonQuad(bb, stack, rgb,
                x1 + px, y1, z1 + pz, edgeA,
                x2 + px, y2, z2 + pz, edgeA,
                x2, y2, z2, centerA,
                x1, y1, z1, centerA);
        // right half: bright centre line -> transparent outer edge
        emitRibbonQuad(bb, stack, rgb,
                x1, y1, z1, centerA,
                x2, y2, z2, centerA,
                x2 - px, y2, z2 - pz, edgeA,
                x1 - px, y1, z1 - pz, edgeA);
    }

    private static void emitRibbonQuad(BufferBuilder bb, PoseStack stack, float[] rgb,
                                       double ax, double ay, double az, float aa,
                                       double bx, double by, double bz, float ba,
                                       double cx, double cy, double cz, float ca,
                                       double dx, double dy, double dz, float da) {
        PoseStack.Pose pose = stack.last();
        // front face
        bb.addVertex(pose, (float) ax, (float) ay, (float) az).setColor(rgb[0], rgb[1], rgb[2], aa);
        bb.addVertex(pose, (float) bx, (float) by, (float) bz).setColor(rgb[0], rgb[1], rgb[2], ba);
        bb.addVertex(pose, (float) cx, (float) cy, (float) cz).setColor(rgb[0], rgb[1], rgb[2], ca);
        bb.addVertex(pose, (float) dx, (float) dy, (float) dz).setColor(rgb[0], rgb[1], rgb[2], da);
        // back face (reversed winding) so the band is visible from above and below
        bb.addVertex(pose, (float) dx, (float) dy, (float) dz).setColor(rgb[0], rgb[1], rgb[2], da);
        bb.addVertex(pose, (float) cx, (float) cy, (float) cz).setColor(rgb[0], rgb[1], rgb[2], ca);
        bb.addVertex(pose, (float) bx, (float) by, (float) bz).setColor(rgb[0], rgb[1], rgb[2], ba);
        bb.addVertex(pose, (float) ax, (float) ay, (float) az).setColor(rgb[0], rgb[1], rgb[2], aa);
    }

    public static void drawManySelectionBoxes(PoseStack stack, Entity player, Collection<BlockPos> positions, Color color) {
        boolean ignoreDepth = settings.renderSelectionBoxesIgnoreDepth.value;
        float lineWidth = settings.pathRenderLineWidthPixels.value;
        BlockStateInterface bsi = new BlockStateInterface(BaritoneAPI.getProvider().getPrimaryBaritone().getPlayerContext());

        // Glow pass
        BufferBuilder glowBB = IRenderer.startLines(color, 0.12f);
        positions.forEach(pos -> {
            BlockState state = bsi.get0(pos);
            VoxelShape shape = state.getShape(player.level(), pos);
            AABB toDraw = (shape.isEmpty() ? Shapes.block().bounds() : shape.bounds()).move(pos);
            IRenderer.emitAABB(glowBB, stack, toDraw, .002D, lineWidth * 2.5f);
        });
        IRenderer.endLines(glowBB, ignoreDepth);

        // Core pass
        BufferBuilder coreBB = IRenderer.startLines(color, 0.7f);
        positions.forEach(pos -> {
            BlockState state = bsi.get0(pos);
            VoxelShape shape = state.getShape(player.level(), pos);
            AABB toDraw = (shape.isEmpty() ? Shapes.block().bounds() : shape.bounds()).move(pos);
            IRenderer.emitAABB(coreBB, stack, toDraw, .002D, lineWidth);
        });
        IRenderer.endLines(coreBB, ignoreDepth);
    }

    public static void drawGoal(PoseStack stack, IPlayerContext ctx, Goal goal, float partialTicks, Color color) {
        drawGoal(null, stack, ctx, goal, partialTicks, color, true);
    }

    private static void drawGoal(@Nullable BufferBuilder bufferBuilder, PoseStack stack, IPlayerContext ctx, Goal goal, float partialTicks, Color color, boolean setupRender) {
        if (!setupRender && bufferBuilder == null) {
            throw new RuntimeException("BufferBuilder must not be null if setupRender is false");
        }
        double renderPosX = posX();
        double renderPosY = posY();
        double renderPosZ = posZ();
        double minX, maxX;
        double minZ, maxZ;
        double minY, maxY;
        double y, y1, y2;
        float pulse = (float) (0.60 + 0.30 * Math.sin(System.nanoTime() / 8.0e8));
        if (!settings.renderGoalAnimated.value) {
            // y = 1 causes rendering issues when the player is at the same y as the top of a block for some reason
            y = 0.999F;
            pulse = 0.75f;
        } else {
            y = Mth.cos((float) (((float) ((System.nanoTime() / 100000L) % 20000L)) / 20000F * Math.PI * 2));
        }
        if (goal instanceof IGoalRenderPos) {
            BlockPos goalPos = ((IGoalRenderPos) goal).getGoalPos();
            minX = goalPos.getX() + 0.002 - renderPosX;
            maxX = goalPos.getX() + 1 - 0.002 - renderPosX;
            minZ = goalPos.getZ() + 0.002 - renderPosZ;
            maxZ = goalPos.getZ() + 1 - 0.002 - renderPosZ;
            if (goal instanceof GoalGetToBlock || goal instanceof GoalTwoBlocks) {
                y /= 2;
            }
            y1 = 1 + y + goalPos.getY() - renderPosY;
            y2 = 1 - y + goalPos.getY() - renderPosY;
            minY = goalPos.getY() - renderPosY;
            maxY = minY + 2;
            if (goal instanceof GoalGetToBlock || goal instanceof GoalTwoBlocks) {
                y1 -= 0.5;
                y2 -= 0.5;
                maxY--;
            }
            drawDankLitGoalBox(bufferBuilder, stack, color, minX, maxX, minZ, maxZ, minY, maxY, y1, y2, setupRender, pulse);
        } else if (goal instanceof GoalXZ) {
            GoalXZ goalPos = (GoalXZ) goal;
            minY = ctx.world().getMinY();
            maxY = ctx.world().getMaxY();

            if (settings.renderGoalXZBeacon.value) {
                // todo: fix beacon renderer (has been broken since at least 1.20.4)
                //  issue with outer beam rendering, probably related to matrix transforms state not matching vanilla
                //  possible solutions:
                //      inject hook into LevelRenderer#renderBlockEntities where the matrices have already been set up correctly
                //      copy out and modify the vanilla beacon render code
                //  also another issue on 1.21.5 is we don't have a simple method call for editing the beacon's depth test
//                return;
            }

            minX = goalPos.getX() + 0.002 - renderPosX;
            maxX = goalPos.getX() + 1 - 0.002 - renderPosX;
            minZ = goalPos.getZ() + 0.002 - renderPosZ;
            maxZ = goalPos.getZ() + 1 - 0.002 - renderPosZ;

            y1 = 0;
            y2 = 0;
            minY -= renderPosY;
            maxY -= renderPosY;
            drawDankLitGoalBox(bufferBuilder, stack, color, minX, maxX, minZ, maxZ, minY, maxY, y1, y2, setupRender, pulse);
        } else if (goal instanceof GoalComposite) {
            // Simple way to determine if goals can be batched, without having some sort of GoalRenderer
            Goal[] subGoals = ((GoalComposite) goal).goals();
            boolean batch = Arrays.stream(subGoals).allMatch(IGoalRenderPos.class::isInstance);
            BufferBuilder buf = bufferBuilder;
            if (batch) {
                boolean ignoreDepth = settings.renderGoalIgnoreDepth.value;
                BufferBuilder fillBB = IRenderer.startFilled(color, pulse * 0.12f);
                for (Goal g : subGoals) {
                    AABB fillAabb = goalFillAabb((IGoalRenderPos) g, g, renderPosX, renderPosY, renderPosZ);
                    if (fillAabb != null) {
                        IRenderer.emitFilledAABB(fillBB, stack, fillAabb);
                    }
                }
                IRenderer.endFilled(fillBB, ignoreDepth);

                buf = IRenderer.startLines(color, pulse);
            }
            for (Goal g : subGoals) {
                drawGoal(buf, stack, ctx, g, partialTicks, color, !batch);
            }
            if (batch) {
                IRenderer.endLines(buf, settings.renderGoalIgnoreDepth.value);
            }
        } else if (goal instanceof GoalInverted) {
            drawGoal(stack, ctx, ((GoalInverted) goal).origin, partialTicks, settings.colorInvertedGoalBox.value);
        } else if (goal instanceof GoalYLevel) {
            GoalYLevel goalpos = (GoalYLevel) goal;
            minX = ctx.player().position().x - settings.yLevelBoxSize.value - renderPosX;
            minZ = ctx.player().position().z - settings.yLevelBoxSize.value - renderPosZ;
            maxX = ctx.player().position().x + settings.yLevelBoxSize.value - renderPosX;
            maxZ = ctx.player().position().z + settings.yLevelBoxSize.value - renderPosZ;
            minY = ((GoalYLevel) goal).level - renderPosY;
            maxY = minY + 2;
            y1 = 1 + y + goalpos.level - renderPosY;
            y2 = 1 - y + goalpos.level - renderPosY;
            drawDankLitGoalBox(bufferBuilder, stack, color, minX, maxX, minZ, maxZ, minY, maxY, y1, y2, setupRender, pulse);
        }
    }

    private static void drawDankLitGoalBox(BufferBuilder bufferBuilder, PoseStack stack, Color colorIn, double minX, double maxX, double minZ, double maxZ, double minY, double maxY, double y1, double y2, boolean setupRender, float pulse) {
        boolean ignoreDepth = settings.renderGoalIgnoreDepth.value;
        float lineWidth = settings.goalRenderLineWidthPixels.value;

        // Filled transparent faces for standalone goals only.
        // GoalComposite (e.g. #mine) batches fill in drawGoal to avoid dozens of separate draw calls.
        if (setupRender) {
            AABB fillBox = new AABB(minX, minY, minZ, maxX, maxY, maxZ);
            BufferBuilder fillBB = IRenderer.startFilled(colorIn, pulse * 0.12f);
            IRenderer.emitFilledAABB(fillBB, stack, fillBox);
            IRenderer.endFilled(fillBB, ignoreDepth);
        }

        if (setupRender) {
            IRenderer.glColor(colorIn, pulse);
            bufferBuilder = IRenderer.startLines(colorIn, pulse);
        }

        renderHorizontalQuad(bufferBuilder, stack, minX, maxX, minZ, maxZ, y1, lineWidth);
        renderHorizontalQuad(bufferBuilder, stack, minX, maxX, minZ, maxZ, y2, lineWidth);

        for (double y = minY; y < maxY; y += 16) {
            double max = Math.min(maxY, y + 16);
            IRenderer.emitLine(bufferBuilder, stack, minX, y, minZ, minX, max, minZ, 0.0, 1.0, 0.0, lineWidth);
            IRenderer.emitLine(bufferBuilder, stack, maxX, y, minZ, maxX, max, minZ, 0.0, 1.0, 0.0, lineWidth);
            IRenderer.emitLine(bufferBuilder, stack, maxX, y, maxZ, maxX, max, maxZ, 0.0, 1.0, 0.0, lineWidth);
            IRenderer.emitLine(bufferBuilder, stack, minX, y, maxZ, minX, max, maxZ, 0.0, 1.0, 0.0, lineWidth);
        }

        if (setupRender) {
            IRenderer.endLines(bufferBuilder, ignoreDepth);
        }
    }

    @Nullable
    private static AABB goalFillAabb(IGoalRenderPos goal, Goal goalInstance, double renderPosX, double renderPosY, double renderPosZ) {
        BlockPos goalPos = goal.getGoalPos();
        double minX = goalPos.getX() + 0.002 - renderPosX;
        double maxX = goalPos.getX() + 1 - 0.002 - renderPosX;
        double minZ = goalPos.getZ() + 0.002 - renderPosZ;
        double maxZ = goalPos.getZ() + 1 - 0.002 - renderPosZ;
        double minY = goalPos.getY() - renderPosY;
        double maxY = minY + 2;
        if (goalInstance instanceof GoalGetToBlock || goalInstance instanceof GoalTwoBlocks) {
            maxY--;
        }
        return new AABB(minX, minY, minZ, maxX, maxY, maxZ);
    }

    private static void renderHorizontalQuad(BufferBuilder bufferBuilder, PoseStack stack, double minX, double maxX, double minZ, double maxZ, double y, float lineWidth) {
        if (y != 0) {
            IRenderer.emitLine(bufferBuilder, stack, minX, y, minZ, maxX, y, minZ, 1.0, 0.0, 0.0, lineWidth);
            IRenderer.emitLine(bufferBuilder, stack, maxX, y, minZ, maxX, y, maxZ, 0.0, 0.0, 1.0, lineWidth);
            IRenderer.emitLine(bufferBuilder, stack, maxX, y, maxZ, minX, y, maxZ, -1.0, 0.0, 0.0, lineWidth);
            IRenderer.emitLine(bufferBuilder, stack, minX, y, maxZ, minX, y, minZ, 0.0, 0.0, -1.0, lineWidth);
        }
    }
}
