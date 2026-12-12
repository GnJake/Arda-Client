package com.gnjake.ardaclient.structure;

import com.gnjake.ardaclient.config.ArdaStore;
import com.gnjake.ardaclient.gui.ArdaTheme;
import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * Finds a walking path from the player to the closest tunnel spawner not yet completed, with A* over the blocks the
 * client has loaded, and marks it with a trail of particles. It searches toward all the nearby spawners at once, so the
 * one it finds is the closest to walk to, not one through the rock in another tunnel. Once it has a spawner it keeps to
 * it, and to the path being followed, unless another is clearly better, so the trail doesn't flip back and forth. It updates every 10 ticks, and a search runs a little
 * each tick until it's done so it never stalls the game. A spawner beyond the loaded area gets a path to the loaded
 * block closest to it, extended as the player walks. It only runs underground, below Y 70, so not in the towers.
 */
public final class TunnelPathfinder {
    /**
     * Ticks between updates: picking the next tunnel, checking whether the path is out of date, and drawing the particle
     * trail.
     */
    private static final int UPDATE_EVERY = 10;
    /** Nodes expanded per tick while a search is under way. */
    private static final int BUDGET = 2000;
    private static final int MAX_NODES = 120_000;
    private static final long RECOMPUTE_AFTER = 15_000L;
    /** The path is found again once the player is this far from where it started. */
    private static final double MOVED = 6.0;
    /** Close enough to the spawner to count as there. */
    private static final double ARRIVED = 3.0;
    private static final int DRAW_RANGE = 48;
    /** Spawners further than this aren't searched for together; the nearest is still headed for beyond it. */
    private static final double SEARCH_RANGE = 192.0;
    private static final int MAX_GOALS = 16;
    /** Another spawner replaces the current one only when it's this much closer to walk to: a share of the walk, plus blocks. */
    private static final double SWITCH_RATIO = 1.25;
    private static final double SWITCH_MARGIN = 12.0;
    /** A new path replaces the one being followed only when it's this many blocks shorter, or gets this much closer. */
    private static final int BETTER_BY = 4;
    /** The player counts as following the path within this many blocks of it. */
    private static final double ON_PATH = 4.0;
    /** Blocks of ground overhead that count as being underground. */
    private static final int UNDERGROUND_DEPTH = 6;
    /** Tunnels are all below this height; the towers above it have roofs that look underground too. */
    private static final int MAX_Y = 70;
    private static final int[][] DIRECTIONS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
    /** Height changes tried for each step, in order: level, step up, then drops. Players drop further than 3 blocks. */
    private static final int[] HEIGHTS = {0, 1, -1, -2, -3, -4, -5, -6};

    private static Search search;
    private static List<BlockPos> path = List.of();
    private static boolean complete;
    private static StructureLog.Structure target;
    /** The spawners the current path or search was aimed at. */
    private static List<StructureLog.Structure> goals = List.of();
    private static BlockPos startedAt = BlockPos.ZERO;
    private static long foundAt;
    private static int ticks;
    /** When another renderer (Meteor's) last drew the path as blocks; particles are skipped meanwhile. */
    private static long highlightedAt;

    private TunnelPathfinder() {
    }

    /** A short description of the path, for the structures screen. */
    public static String status() {
        if (!ArdaStore.data.tunnelPath) {
            return "Path to next tunnel: Off";
        }

        if (minecraft().player != null && !underground(minecraft().level, minecraft().player.blockPosition())) {
            return "Path to next tunnel: shown once you are underground, below Y " + MAX_Y + ".";
        }

        if (target == null) {
            return "No tunnel left to run. Log tunnel spawners, or wait for Harad to refresh.";
        }

        if (search != null && path.isEmpty()) {
            return "Finding a path to " + target.name() + "...";
        }

        String where = target.name() + " at " + StructureLogger.coordinates(target);
        return complete ? path.size() + " blocks to " + where : "Partial path toward " + where + " (beyond loaded area)";
    }

    public static void tick(Minecraft minecraft) {
        // A search under way keeps its slice every tick, so a new path still shows up quickly.
        if (search != null && ArdaStore.data.tunnelPath && minecraft.level != null && minecraft.player != null && search.step(BUDGET)) {
            found(search, minecraft.player.blockPosition());
            search = null;
        }

        if (++ticks % UPDATE_EVERY != 0) {
            return;
        }

        // Before picking the next tunnel, so one someone else has run isn't chosen.
        StructureLogger.checkBossBars(minecraft);

        if (!ArdaStore.data.tunnelPath || minecraft.player == null || minecraft.level == null || !StructureLogger.inHarad(minecraft)) {
            clear();
            return;
        }

        BlockPos here = minecraft.player.blockPosition();
        if (!underground(minecraft.level, here)) {
            clear();
            return;
        }

        if (target != null && (target.completed() || !StructureLog.of(StructureLog.Kind.TUNNEL).contains(target))) {
            target = null;
        }

        List<StructureLog.Structure> nearby = nearbyTunnels(here);
        StructureLog.Structure arrived = nearby.isEmpty() || !nearby.getFirst().pos().closerThan(here, ARRIVED) ? null : nearby.getFirst();
        if (nearby.isEmpty() || arrived != null) {
            target = arrived;
            goals = nearby;
            path = List.of();
            search = null;
            return;
        }

        // The spawner being headed for stays a goal even once it's further than the rest.
        List<StructureLog.Structure> wanted = new ArrayList<>(nearby);
        if (target != null && !wanted.contains(target)) {
            wanted.add(target);
        }

        // Compared as sets: the order changes with every step, which isn't a reason to search again.
        long now = System.currentTimeMillis();
        boolean stale = !Set.copyOf(wanted).equals(Set.copyOf(goals)) || !here.closerThan(startedAt, MOVED) || now - foundAt > RECOMPUTE_AFTER;
        if (search == null && stale) {
            goals = List.copyOf(wanted);
            startedAt = here;
            search = new Search(minecraft.level, here, goals, target);
        }

        if (now - highlightedAt > 1000L) {
            draw(minecraft.level, here);
        }
    }

    /**
     * Takes a finished search's path, unless the player is following a path to the same spawner and the new one isn't
     * clearly better: then the old one stays, from where the player is, so equally good routes don't take turns.
     */
    private static void found(Search done, BlockPos here) {
        List<BlockPos> next = done.result();
        StructureLog.Structure nextTarget = done.target();
        foundAt = System.currentTimeMillis();
        int at = nearestIndex(path, here);
        if (nextTarget == target && at >= 0 && (complete || !done.reached)) {
            List<BlockPos> rest = path.subList(at, path.size());
            boolean better = complete
                ? done.reached && next.size() < rest.size() - BETTER_BY
                : Search.estimate(next.getLast(), target) < Search.estimate(rest.getLast(), target) - BETTER_BY;
            if (!better) {
                path = List.copyOf(rest);
                return;
            }
        }

        path = next;
        complete = done.reached;
        target = nextTarget;
    }

    /** The index of the path node closest to the player, or -1 when the player isn't on the path. */
    private static int nearestIndex(List<BlockPos> nodes, BlockPos here) {
        int nearest = -1;
        double nearestDistance = ON_PATH * ON_PATH;
        for (int index = 0; index < nodes.size(); index++) {
            double distance = nodes.get(index).distSqr(here);
            if (distance <= nearestDistance) {
                nearest = index;
                nearestDistance = distance;
            }
        }

        return nearest;
    }

    /** Tunnels are underground; on the surface the path would only lead into the ground. */
    private static boolean underground(ClientLevel level, BlockPos pos) {
        return pos.getY() < MAX_Y && !level.canSeeSky(pos.above()) && level.getHeight(Heightmap.Types.WORLD_SURFACE, pos.getX(), pos.getZ()) - pos.getY() > UNDERGROUND_DEPTH;
    }

    /** The current path, from the player toward the next tunnel. */
    public static List<BlockPos> path() {
        return path;
    }

    /** The tunnel the path leads to, or null. */
    public static StructureLog.Structure target() {
        return target;
    }

    /** Called by a renderer that drew the path as highlighted blocks, so the particle trail stops. */
    public static void highlighted() {
        highlightedAt = System.currentTimeMillis();
    }

    private static Minecraft minecraft() {
        return Minecraft.getInstance();
    }

    private static void clear() {
        search = null;
        path = List.of();
        target = null;
        goals = List.of();
    }

    /**
     * The tunnel spawners not completed since Harad refreshed that are near enough to search for together, closest
     * first, or just the closest when none is.
     */
    private static List<StructureLog.Structure> nearbyTunnels(BlockPos from) {
        List<StructureLog.Structure> open = new ArrayList<>();
        for (StructureLog.Structure entry : StructureLog.of(StructureLog.Kind.TUNNEL)) {
            if (!entry.completed()) {
                open.add(entry);
            }
        }

        open.sort(java.util.Comparator.comparingDouble(entry -> entry.pos().distSqr(from)));
        int count = 0;
        while (count < open.size() && count < MAX_GOALS && open.get(count).pos().closerThan(from, SEARCH_RANGE)) {
            count++;
        }

        return List.copyOf(open.subList(0, Math.min(open.size(), Math.max(1, count))));
    }

    private static void draw(ClientLevel level, BlockPos here) {
        int size = path.size();
        for (int index = 0; index < size; index++) {
            BlockPos node = path.get(index);
            if (node.closerThan(here, DRAW_RANGE)) {
                int color = ArdaTheme.accentAt(size <= 1 ? 0.0 : index / (double)(size - 1)) & 0xFFFFFF;
                level.addParticle(new DustParticleOptions(color, 2.5F), node.getX() + 0.5, node.getY() + 0.3, node.getZ() + 0.5, 0.0, 0.0, 0.0);
            }
        }
    }

    /**
     * A* from the player's feet to a block next to any of the spawners. With a preferred spawner (the one already being
     * headed for), it keeps going after reaching another, and only gives the preferred one up when it's clearly further
     * to walk or can't be reached.
     */
    private static final class Search {
        private final ClientLevel level;
        private final List<StructureLog.Structure> goals;
        private final StructureLog.Structure preferred;
        private final PriorityQueue<Node> open = new PriorityQueue<>();
        private final Long2DoubleOpenHashMap cost = new Long2DoubleOpenHashMap();
        private final Long2LongOpenHashMap cameFrom = new Long2LongOpenHashMap();
        private final LongOpenHashSet closed = new LongOpenHashSet();
        private long best;
        private double bestDistance = Double.MAX_VALUE;
        private long end;
        private boolean reached;
        private StructureLog.Structure found;
        /** The closest node to the preferred spawner, for a partial path toward it. */
        private long preferredBest;
        private double preferredDistance = Double.MAX_VALUE;
        /** The first other spawner reached, while still looking for the preferred one. */
        private StructureLog.Structure other;
        private long otherEnd;
        private double otherCost;

        Search(ClientLevel level, BlockPos start, List<StructureLog.Structure> goals, StructureLog.Structure preferred) {
            this.level = level;
            this.goals = goals;
            this.preferred = preferred;
            long key = start.asLong();
            this.cost.defaultReturnValue(Double.MAX_VALUE);
            this.cost.put(key, 0.0);
            this.open.add(new Node(key, this.estimate(start)));
            this.best = key;
            this.preferredBest = key;
            this.end = key;
        }

        private boolean finish(long end, StructureLog.Structure goal) {
            this.end = end;
            this.reached = true;
            this.found = goal;
            return true;
        }

        /** Expands up to {@code budget} nodes, returning true once the search is over. */
        boolean step(int budget) {
            for (int count = 0; count < budget; count++) {
                Node node = this.open.poll();
                boolean tooFar = this.other != null && node != null && node.score > this.otherCost * SWITCH_RATIO + SWITCH_MARGIN;
                if (node == null || this.closed.size() >= MAX_NODES || tooFar) {
                    if (this.other != null) {
                        // The preferred spawner is clearly further, or can't be reached: take the other.
                        return this.finish(this.otherEnd, this.other);
                    }

                    // Not reached: a partial path, toward the preferred spawner if there is one.
                    this.end = this.preferred != null ? this.preferredBest : this.best;
                    return true;
                }

                if (!this.closed.add(node.pos)) {
                    continue;
                }

                BlockPos pos = BlockPos.of(node.pos);
                double distance = this.estimate(pos);
                if (distance < this.bestDistance) {
                    this.bestDistance = distance;
                    this.best = node.pos;
                }

                if (this.preferred != null) {
                    double toPreferred = estimate(pos, this.preferred);
                    if (toPreferred < this.preferredDistance) {
                        this.preferredDistance = toPreferred;
                        this.preferredBest = node.pos;
                    }
                }

                for (StructureLog.Structure goal : this.goals) {
                    if (Math.abs(pos.getY() - goal.y) <= 3 && horizontal(pos, goal.pos()) <= 2.5) {
                        if (this.preferred == null || goal == this.preferred) {
                            return this.finish(node.pos, goal);
                        }

                        if (this.other == null) {
                            this.other = goal;
                            this.otherEnd = node.pos;
                            this.otherCost = this.cost.get(node.pos);
                        }
                    }
                }

                this.expand(pos, node.pos);
            }

            return false;
        }

        private void expand(BlockPos pos, long key) {
            double here = this.cost.get(key);
            for (int[] direction : DIRECTIONS) {
                boolean diagonal = direction[0] != 0 && direction[1] != 0;
                if (diagonal && !(this.clear(pos.offset(direction[0], 0, 0)) && this.clear(pos.offset(0, 0, direction[1])))) {
                    continue;
                }

                for (int height : HEIGHTS) {
                    // Diagonal steps stay level, so a step up or down never cuts through a corner.
                    if (diagonal && height != 0) {
                        break;
                    }

                    BlockPos next = pos.offset(direction[0], height, direction[1]);
                    if (!this.canStep(pos, next, height)) {
                        continue;
                    }

                    double step = (diagonal ? 1.414 : 1.0) + (height > 0 ? 0.6 : -height * 0.3);
                    this.consider(key, next, here + step);
                    break;
                }
            }

            // Ladders and vines climb, and water swims, straight up and down.
            if (this.climbable(pos) || this.water(pos)) {
                for (int height : new int[]{1, -1}) {
                    BlockPos next = pos.above(height);
                    if (this.standable(next) || this.climbable(next) || this.water(next) && this.passable(next)) {
                        this.consider(key, next, here + 1.2);
                    }
                }
            }
        }

        private boolean canStep(BlockPos from, BlockPos to, int height) {
            if (!this.standable(to)) {
                return false;
            }

            if (height > 0) {
                // Jumping up needs headroom above the current spot.
                return this.passable(from.above(2));
            }

            // Dropping down needs the space above the landing spot to be open all the way down.
            for (int y = 0; y > height; y--) {
                if (!this.clear(to.above(-height + y))) {
                    return false;
                }
            }

            return true;
        }

        private void consider(long from, BlockPos next, double total) {
            long key = next.asLong();
            if (total < this.cost.get(key) && !this.closed.contains(key)) {
                this.cost.put(key, total);
                this.cameFrom.put(key, from);
                this.open.add(new Node(key, total + this.estimate(next)));
            }
        }

        private double estimate(BlockPos pos) {
            double best = Double.MAX_VALUE;
            for (StructureLog.Structure goal : this.goals) {
                best = Math.min(best, estimate(pos, goal));
            }

            return best;
        }

        static double estimate(BlockPos pos, StructureLog.Structure goal) {
            double dx = Math.abs(pos.getX() - goal.x);
            double dz = Math.abs(pos.getZ() - goal.z);
            return Math.max(dx, dz) + 0.414 * Math.min(dx, dz) + Math.abs(pos.getY() - goal.y) * 0.8;
        }

        /** The spawner the path reaches, or for a partial path the preferred one, or else the one it gets closest to. */
        StructureLog.Structure target() {
            if (this.found != null) {
                return this.found;
            }

            if (this.preferred != null) {
                return this.preferred;
            }

            BlockPos end = BlockPos.of(this.end);
            StructureLog.Structure closest = this.goals.getFirst();
            for (StructureLog.Structure goal : this.goals) {
                if (estimate(end, goal) < estimate(end, closest)) {
                    closest = goal;
                }
            }

            return closest;
        }

        private static double horizontal(BlockPos a, BlockPos b) {
            return Math.hypot(a.getX() - b.getX(), a.getZ() - b.getZ());
        }

        /** Somewhere the player can stand: two open blocks with something to stand on, or a ladder or water. */
        private boolean standable(BlockPos pos) {
            if (!this.level.isLoaded(pos) || !this.clear(pos)) {
                return false;
            }

            BlockState below = this.level.getBlockState(pos.below());
            return !below.getCollisionShape(this.level, pos.below()).isEmpty() && !below.getFluidState().is(FluidTags.LAVA)
                || this.climbable(pos) || this.water(pos);
        }

        private boolean water(BlockPos pos) {
            return this.level.getFluidState(pos).is(FluidTags.WATER);
        }

        /** Room for the player's feet and head. */
        private boolean clear(BlockPos pos) {
            return this.passable(pos) && this.passable(pos.above());
        }

        private boolean passable(BlockPos pos) {
            BlockState state = this.level.getBlockState(pos);
            return state.getCollisionShape(this.level, pos).isEmpty() && !state.getFluidState().is(FluidTags.LAVA);
        }

        private boolean climbable(BlockPos pos) {
            return this.level.getBlockState(pos).is(BlockTags.CLIMBABLE);
        }

        List<BlockPos> result() {
            List<BlockPos> nodes = new ArrayList<>();
            long key = this.end;
            nodes.add(BlockPos.of(key));
            while (this.cameFrom.containsKey(key)) {
                key = this.cameFrom.get(key);
                nodes.add(BlockPos.of(key));
            }

            Collections.reverse(nodes);
            return List.copyOf(nodes);
        }

        private record Node(long pos, double score) implements Comparable<Node> {
            @Override
            public int compareTo(Node other) {
                return Double.compare(this.score, other.score);
            }
        }
    }
}
