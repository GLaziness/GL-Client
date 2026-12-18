package mindustry.client.utils;

import arc.*;
import arc.math.geom.*;
import arc.struct.*;
import arc.util.*;
import mindustry.client.*;
import mindustry.client.antigrief.*;
import mindustry.content.*;
import mindustry.entities.units.*;
import mindustry.game.EventType.*;
import mindustry.gen.*;
import mindustry.world.*;
import mindustry.world.blocks.*;
import mindustry.world.blocks.distribution.*;
import mindustry.world.blocks.distribution.ItemBridge.*;
import mindustry.world.blocks.liquid.*;
import mindustry.world.blocks.power.*;

import static mindustry.Vars.*;

/**
 * GL: when a plastanium (or surge) conveyor line is drawn straight across other conveyors, ducts or conduits,
 * the crossed lines get a bridge over the new line instead of being cut. Works next to or right against
 * lines that were already bridged: the existing bridges are relinked or moved so they jump over all of them.
 * Enabled with the "plastbridges" setting (side panel button).
 */
public class PlastaniumCrossings{
    /** Line plans that can only be placed after the conduit under them is deconstructed. */
    private static final Seq<BuildPlan> pending = new Seq<>();
    private static final ObjectFloatMap<BuildPlan> pendingSince = new ObjectFloatMap<>();
    private static final float pendingTimeout = 60f * 120f;
    /** Bridges placed by this class must not be auto-linked to the last placed bridge. */
    private static final IntSet noAutoLink = new IntSet();
    /** Bridge plans generated for the line currently being drawn. */
    private static final Seq<BuildPlan> generated = new Seq<>();
    private static final Seq<BuildPlan> result = new Seq<>();
    /** Ends of the phase bridges of the line being drawn, they need a power node. */
    private static final Seq<Tile> phaseEnds = new Seq<>();
    /** Phase bridges each generated power node has to be linked to once everything is built. */
    private static final ObjectMap<BuildPlan, IntSeq> nodeTargets = new ObjectMap<>();
    /** Built (or being built) power nodes waiting to be linked to their phase bridges. */
    private static final Seq<NodeLinks> pendingLinks = new Seq<>();
    private static final Interval linkTimer = new Interval();
    /** Power nodes under the line being drawn that were (or could not be) moved to the side. */
    private static final IntSet movedNodes = new IntSet(), failedNodes = new IntSet();
    /** Bridges placed by other tools (the auto drill placer): position -> the bridge it must link to. */
    private static final IntIntMap managedLinks = new IntIntMap();
    private static final IntFloatMap managedSince = new IntFloatMap();

    private static class NodeLinks{
        int pos;
        IntSeq targets;
        float since = Time.time;
    }

    static{
        Events.run(Trigger.update, PlastaniumCrossings::updatePending);
        Events.on(WorldLoadEvent.class, e -> {
            pending.clear();
            pendingSince.clear();
            noAutoLink.clear();
            pendingLinks.clear();
            managedLinks.clear();
            managedSince.clear();
        });
    }

    public static boolean enabled(){
        return Core.settings.getBool("plastbridges", false);
    }

    /** Called from {@link StackConveyor#handlePlacementLine}: adds bridge plans for every crossed line. */
    public static void handleLine(Seq<BuildPlan> plans){
        generated.clear();
        nodeTargets.clear();
        if(!enabled() || plans.isEmpty()) return;
        result.clear();
        phaseEnds.clear();

        movedNodes.clear();
        failedNodes.clear();
        for(BuildPlan plan : plans){
            if(!moveNode(plans, plan) && !crossLine(plans, plan)) result.add(plan);
        }

        if(!phaseEnds.isEmpty()) placeNodes();

        plans.set(result);
        result.clear();
    }

    /** Tries to bridge the line crossed at this plan. Returns false if the tile is left to the vanilla behaviour. */
    private static boolean crossLine(Seq<BuildPlan> plans, BuildPlan plan){
        Tile tile = plan.tile();
        if(tile == null || tile.build == null || tile.build.tile != tile) return false;
        Block family = bridgeFor(tile.block());
        if(family == null || !family.unlockedNow()) return false;

        int dir = flowDirection(tile.build);
        // only lines running across ours, not along it
        if(dir == -1 || dir % 2 == plan.rotation % 2) return false;

        // too many conveyors for a normal bridge: phase bridges reach further
        Block phase = phaseFor(family);
        int range = family instanceof ItemBridge b ? b.range : ((DirectionBridge)family).range;
        int maxRange = phase != null && phase.unlockedNow() ? ((ItemBridge)phase).range : range;

        Tile src = skipConveyors(plans, tile, (dir + 2) % 4, maxRange);
        Tile dst = skipConveyors(plans, tile, dir, maxRange);
        if(!partOfLine(src, family, dir) || !partOfLine(dst, family, dir)) return false;
        int distance = Math.abs(src.x - dst.x) + Math.abs(src.y - dst.y);
        if(distance > maxRange) return false;
        Block bridge = distance > range ? phase : family;
        // an end that already is a bridge (e.g. the input of a phase bridge next to the new line) is kept and chained to,
        // so the new bridge has to be of the same kind; the bigger one wins if both ends are bridges
        ItemBridge kept = null;
        for(Tile end : new Tile[]{src, dst}){
            if(end.block() instanceof ItemBridge existing && existing.unlockedNow() && existing.range >= distance
                && (kept == null || existing.range > kept.range)){
                kept = existing;
            }
        }
        if(kept != null) bridge = kept;

        // a bridge of another kind at an end (e.g. a bridge conveyor next to a phase bridge) can't be chained to:
        // follow it to its far end and rebuild the whole jump with the chosen bridge
        Seq<Tile> removed = new Seq<>();
        if(bridge instanceof ItemBridge chosen){
            Tile newSrc = followBack(src, chosen, removed);
            Tile newDst = followForward(dst, chosen, removed);
            if(Math.abs(newSrc.x - newDst.x) + Math.abs(newSrc.y - newDst.y) > chosen.range || removed.contains(t -> onLine(plans, t))) return false;
            src = newSrc;
            dst = newDst;
        }

        // bridges first, so the crossed line never feeds into the new conveyor
        if(bridge instanceof ItemBridge){
            // both ends must be the same bridge: an existing one of that kind only gets relinked, anything else is replaced
            add(new BuildPlan(src.x, src.y, dir, bridge, new Point2(dst.x - src.x, dst.y - src.y)));
            if(dst.block() != bridge) add(new BuildPlan(dst.x, dst.y, dir, bridge));
            if(bridge.hasPower && bridge.consumesPower){ // consumesPower alone is true by default
                if(!powered(src, bridge)) phaseEnds.add(src);
                if(!powered(dst, bridge)) phaseEnds.add(dst);
            }
        }else{
            // direction bridges link to the next bridge in front by themselves
            if(src.block() != bridge) add(new BuildPlan(src.x, src.y, dir, bridge));
            if(dst.block() != bridge) add(new BuildPlan(dst.x, dst.y, dir, bridge));
        }

        // the old middle of a rebuilt bridge chain goes away
        for(Tile t : removed){
            BuildPlan breaking = new BuildPlan(t.x, t.y);
            breaking.block = t.block();
            result.add(breaking);
        }

        if(Build.validPlace(plan.block, player.team(), plan.x, plan.y, plan.rotation)){
            result.add(plan);
        }else{
            // conduits can't be replaced by a conveyor: break it, the conveyor is placed once the tile is free
            // (the conveyor plan rides in the config and is only queued when the line is confirmed, see flushed())
            BuildPlan breaking = new BuildPlan(plan.x, plan.y);
            breaking.block = tile.block();
            breaking.config = plan.copy();
            result.add(breaking);
        }
        return true;
    }

    /** From the output of a bridge of another kind, walks back to the input feeding it. */
    private static Tile followBack(Tile end, ItemBridge chosen, Seq<Tile> removed){
        Tile t = end;
        for(int i = 0; i < 4; i++){
            if(!(t.block() instanceof ItemBridge other) || other == chosen || !(t.build instanceof ItemBridgeBuild b) || b.incoming.size == 0) break;
            Tile in = world.tile(b.incoming.first());
            if(in == null || in.block() != other) break;
            removed.add(t);
            t = in;
        }
        return t;
    }

    /** From the input of a bridge of another kind, walks forward to the output it feeds. */
    private static Tile followForward(Tile end, ItemBridge chosen, Seq<Tile> removed){
        Tile t = end;
        for(int i = 0; i < 4; i++){
            if(!(t.block() instanceof ItemBridge other) || other == chosen || !(t.build instanceof ItemBridgeBuild b)) break;
            Tile link = world.tile(b.link);
            if(link == null || !other.linkValid(t, link)) break;
            removed.add(t);
            t = link;
        }
        return t;
    }

    private static void add(BuildPlan plan){
        result.add(plan);
        generated.add(plan);
    }

    /** Walks from the crossing along the crossed line past every plastanium conveyor (planned or built). */
    private static @Nullable Tile skipConveyors(Seq<BuildPlan> plans, Tile from, int dir, int range){
        Tile tile = from;
        for(int i = 0; i <= range; i++){
            tile = tile.nearby(dir);
            if(tile == null) return null;
            boolean conveyor = onLine(plans, tile) || tile.build instanceof StackConveyor.StackConveyorBuild;
            if(!conveyor) return tile;
        }
        return null;
    }

    /** Whether the tile belongs to the crossed line: the same kind of conveyor/conduit flowing the same way, or its bridge. */
    private static boolean partOfLine(@Nullable Tile tile, Block family, int dir){
        if(tile == null || tile.build == null || tile.build.tile != tile || bridgeFor(tile.block()) != family) return false;
        if(tile.block() instanceof ItemBridge) return true;
        return tile.build.rotation == dir;
    }

    /** An existing phase bridge that already has power does not need a new node. */
    private static boolean powered(Tile tile, Block bridge){
        return tile.block() == bridge && tile.build.power != null && tile.build.power.status > 0.01f;
    }

    private static @Nullable Block phaseFor(Block family){
        if(family == Blocks.itemBridge) return Blocks.phaseConveyor;
        if(family == Blocks.bridgeConduit) return Blocks.phaseConduit;
        return null;
    }

    /**
     * Adds power nodes that reach every phase bridge end of the line. A power node is used where it reaches as many
     * ends as a large one would, a large node otherwise. The nodes connect to the grid by themselves when built.
     */
    private static void placeNodes(){
        IntSet occupied = occupiedBy(result, null);
        Seq<Tile> left = phaseEnds.copy();
        Seq<Tile> linked = new Seq<>();

        while(!left.isEmpty()){
            Tile center = left.first();
            Tile best = null;
            PowerNode bestNode = null;
            int bestCount = 0;
            float bestDst = Float.MAX_VALUE;

            for(Block block : new Block[]{Blocks.powerNode, Blocks.powerNodeLarge}){
                if(!(block instanceof PowerNode node) || !node.unlockedNow()) continue;
                int r = (int)node.laserRange + 1;
                // keep one link free for the grid
                int maxTargets = node.maxNodes - 1;

                for(int dx = -r; dx <= r; dx++){
                    for(int dy = -r; dy <= r; dy++){
                        Tile c = world.tile(center.x + dx, center.y + dy);
                        if(c == null || !node.overlaps(c, center) || !free(c, node, occupied)) continue;
                        int count = Math.min(left.count(t -> node.overlaps(c, t)), maxTargets);
                        float dst = c.dst2(center);
                        // the large node only wins when it reaches more ends
                        if(count > bestCount || (count == bestCount && node == bestNode && dst < bestDst)){
                            best = c;
                            bestNode = node;
                            bestCount = count;
                            bestDst = dst;
                        }
                    }
                }
            }

            if(best == null) break;

            Tile at = best;
            PowerNode node = bestNode;
            linked.clear();
            for(Tile t : left){
                if(linked.size < bestCount && node.overlaps(at, t)) linked.add(t);
            }
            left.removeAll(linked);

            BuildPlan plan = new BuildPlan(at.x, at.y, 0, node);
            add(plan);
            IntSeq targets = new IntSeq();
            for(Tile t : linked) targets.add(t.pos());
            nodeTargets.put(plan, targets);
            at.getLinkedTilesAs(node, tempTiles).each(t -> occupied.add(t.pos()));
        }
    }

    private static final Seq<Tile> tempTiles = new Seq<>();

    /** Every tile covered by the given plans (and optionally by the line itself). */
    private static IntSet occupiedBy(Seq<BuildPlan> plans, @Nullable Seq<BuildPlan> line){
        IntSet occupied = new IntSet();
        occupy(plans, occupied);
        if(line != null) occupy(line, occupied);
        return occupied;
    }

    private static void occupy(Seq<BuildPlan> plans, IntSet occupied){
        for(BuildPlan plan : plans){
            Tile tile = plan.tile();
            if(tile == null) continue;
            if(plan.block == null || plan.block.size == 1) occupied.add(tile.pos());
            else tile.getLinkedTilesAs(plan.block, tempTiles).each(t -> occupied.add(t.pos()));
        }
    }

    /**
     * A power node under the line is rebuilt next to it with the same links, then the old one is removed
     * and the conveyor takes its place. Returns false if there is no power node here or no room for it.
     */
    private static boolean moveNode(Seq<BuildPlan> plans, BuildPlan plan){
        Tile tile = plan.tile();
        if(tile == null || !(tile.build instanceof PowerNode.PowerNodeBuild build) || build.team != player.team()) return false;
        if(!(build.block instanceof PowerNode node) || !node.unlockedNow()) return false;

        int key = build.pos();
        if(failedNodes.contains(key)) return false;
        if(movedNodes.add(key) && !placeMovedNodes(plans, build, node)){
            failedNodes.add(key);
            movedNodes.remove(key);
            return false;
        }

        // the conveyor can't replace a node: break it, the conveyor is placed once the tile is free
        BuildPlan breaking = new BuildPlan(plan.x, plan.y);
        breaking.block = build.block;
        breaking.config = plan.copy();
        result.add(breaking);
        return true;
    }

    /**
     * Rebuilds the node next to the line. If one spot can't reach everything the old node was connected to
     * (e.g. a chain of nodes running across the line), a second node is placed on the other side and the two are linked.
     */
    private static boolean placeMovedNodes(Seq<BuildPlan> plans, Building build, PowerNode node){
        Seq<Building> targets = nodeTargets(build);
        IntSet occupied = occupiedBy(result, plans);

        // a busy node may not fit its links into a power node (range or link count): try a large one as well
        NodeMove best = tryMove(build, node, targets, occupied);
        if((best == null || best.kept < targets.size) && node != Blocks.powerNodeLarge && Blocks.powerNodeLarge.unlockedNow()){
            NodeMove large = tryMove(build, (PowerNode)Blocks.powerNodeLarge, targets, occupied);
            if(large != null && (best == null || large.kept > best.kept)) best = large;
        }
        // better to leave the node where it is than to cut the grid
        if(best == null || (best.kept == 0 && targets.size > 0)) return false;

        // the new nodes go first so the grid is never cut
        BuildPlan planA = new BuildPlan(best.a.x, best.a.y, 0, best.node, linksFrom(best.node, best.a, targets));
        add(planA);
        if(best.b != null){
            add(new BuildPlan(best.b.x, best.b.y, 0, best.node, linksFrom(best.node, best.b, best.leftForB)));
            // link the two halves once both exist
            nodeTargets.put(planA, IntSeq.with(best.b.pos()));
        }
        return true;
    }

    private static class NodeMove{
        PowerNode node;
        Tile a;
        @Nullable Tile b;
        Seq<Building> leftForB;
        int kept;
    }

    /** One node next to the line, plus a second one on the other side if the first can't reach everything. */
    private static @Nullable NodeMove tryMove(Building build, PowerNode node, Seq<Building> targets, IntSet taken){
        IntSet occupied = new IntSet();
        occupied.addAll(taken);

        Tile a = findNodeSpot(build, node, targets, occupied, null);
        if(a == null) return null;
        NodeMove move = new NodeMove();
        move.node = node;
        move.a = a;
        move.kept = keptBy(node, a, targets);
        move.leftForB = targets.select(t -> !covers(node, a, t));

        if(!move.leftForB.isEmpty() && move.kept > 0){
            a.getLinkedTilesAs(node, tempTiles).each(t -> occupied.add(t.pos()));
            Tile spot = findNodeSpot(build, node, move.leftForB, occupied, a);
            if(spot != null && move.leftForB.contains(t -> covers(node, spot, t))){
                move.b = spot;
                move.kept += keptBy(node, spot, move.leftForB);
            }
        }
        return move;
    }

    /** How many targets a node at this spot keeps, with lasers limited by the node's link count. */
    private static int keptBy(PowerNode node, Tile at, Seq<Building> targets){
        int touching = targets.count(t -> touches(node, at, t));
        int lasers = targets.count(t -> !touches(node, at, t) && inRange(node, at, t));
        return touching + Math.min(lasers, node.maxNodes - 1);
    }

    /** Buildings the old node is connected to: its lasers, plus the buildings it powers by touching them. */
    private static Seq<Building> nodeTargets(Building build){
        Seq<Building> out = new Seq<>();
        for(int i = 0; i < build.power.links.size; i++){
            Building other = world.build(build.power.links.get(i));
            if(other != null && !out.contains(other)) out.add(other);
        }
        for(Building other : build.proximity){
            if(other.power == null || !other.block.connectedPower || other.block instanceof StackConveyor || out.contains(other)) continue;
            out.add(other);
        }
        return out;
    }

    /** Free spot closest to the old node that reaches the most targets (and the other new node, if given). */
    private static @Nullable Tile findNodeSpot(Building build, PowerNode node, Seq<Building> targets, IntSet occupied, @Nullable Tile mustReach){
        Tile best = null;
        int bestKept = -1;
        float bestDst = Float.MAX_VALUE;
        int r = 4 + node.size;

        for(int dx = -r; dx <= r; dx++){
            for(int dy = -r; dy <= r; dy++){
                Tile c = world.tile(build.tile.x + dx, build.tile.y + dy);
                if(c == null || !free(c, node, occupied)) continue;
                if(mustReach != null && !node.overlaps(c, mustReach) && !node.overlaps(mustReach, c)) continue;
                int kept = targets.count(t -> covers(node, c, t));
                float dst = c.dst2(build.tile);
                if(kept > bestKept || (kept == bestKept && dst < bestDst)){
                    best = c;
                    bestKept = kept;
                    bestDst = dst;
                }
            }
        }
        return best;
    }

    /** Whether a node at this spot keeps the target powered: by laser, or by touching it. */
    private static boolean covers(PowerNode node, Tile at, Building other){
        return touches(node, at, other) || inRange(node, at, other);
    }

    private static boolean touches(PowerNode node, Tile at, Building other){
        Seq<Tile> tiles = at.getLinkedTilesAs(node, new Seq<>());
        return tiles.contains(t -> {
            for(int d = 0; d < 4; d++){
                Tile n = t.nearby(d);
                if(n != null && n.build == other) return true;
            }
            return false;
        });
    }

    /** Laser links (relative to the spot) to the targets the node reaches; touching ones need no laser. */
    private static Point2[] linksFrom(PowerNode node, Tile at, Seq<Building> targets){
        Seq<Point2> out = new Seq<>();
        for(Building other : targets){
            if(out.size >= node.maxNodes - 1) break;
            if(!touches(node, at, other) && inRange(node, at, other)) out.add(new Point2(other.tileX() - at.x, other.tileY() - at.y));
        }
        return out.toArray(Point2.class);
    }

    private static boolean inRange(PowerNode node, Tile from, Building other){
        return node.overlaps(from, other.tile) || (other.block instanceof PowerNode on && on.overlaps(other.tile, from));
    }

    private static boolean free(Tile tile, Block node, IntSet occupied){
        if(!Build.validPlace(node, player.team(), tile.x, tile.y, 0)) return false;
        return !tile.getLinkedTilesAs(node, tempTiles).contains(t -> occupied.contains(t.pos()));
    }

    /** Direction items flow through this building, or -1 if unknown. */
    private static int flowDirection(Building build){
        if(build instanceof ItemBridgeBuild b){
            Tile link = world.tile(b.link);
            if(link != null && ((ItemBridge)b.block).linkValid(b.tile, link)) return dirTo(b.tile, link);
            for(int i = 0; i < b.incoming.size; i++){
                Tile in = world.tile(b.incoming.get(i));
                if(in != null) return dirTo(in, b.tile);
            }
            return -1;
        }
        return build.rotation;
    }

    private static int dirTo(Tile from, Tile to){
        if(from.x == to.x) return to.y > from.y ? 1 : 3;
        if(from.y == to.y) return to.x > from.x ? 0 : 2;
        return -1;
    }

    /** The bridge used for this block's kind of line, or null if it is not a line we can fix. */
    private static @Nullable Block bridgeFor(Block block){
        if(block instanceof StackConveyor) return null;
        if(block == Blocks.itemBridge || block == Blocks.bridgeConduit || block == Blocks.ductBridge || block == Blocks.reinforcedBridgeConduit) return block;
        if(block == Blocks.phaseConveyor) return Blocks.itemBridge;
        if(block == Blocks.phaseConduit) return Blocks.bridgeConduit;
        if(block instanceof Conveyor) return Blocks.itemBridge;
        if(block instanceof Duct) return Blocks.ductBridge;
        if(block instanceof Conduit) return block == Blocks.reinforcedConduit ? Blocks.reinforcedBridgeConduit : Blocks.bridgeConduit;
        return null;
    }

    private static boolean onLine(Seq<BuildPlan> plans, Tile tile){
        return plans.contains(p -> p.x == tile.x && p.y == tile.y);
    }

    /** Called by {@link mindustry.input.InputHandler#flushPlans} for every plan of a confirmed line. */
    public static void flushed(BuildPlan plan){
        if(generated.contains(p -> p == plan)){
            Tile tile = plan.tile();
            if(tile != null && tile.build != null && tile.block() == plan.block){
                // an already built bridge can't be placed again, so it is relinked directly
                if(plan.config != null) ClientVars.configs.add(new ConfigRequest(tile.build, plan.config));
            }else{
                noAutoLink.add(Point2.pack(plan.x, plan.y));
            }

            IntSeq targets = nodeTargets.get(plan);
            if(targets != null){
                NodeLinks links = new NodeLinks();
                links.pos = Point2.pack(plan.x, plan.y);
                links.targets = new IntSeq(targets);
                pendingLinks.add(links);
            }
        }
        if(!plan.breaking || !(plan.config instanceof BuildPlan later)) return;
        pending.remove(p -> p.x == later.x && p.y == later.y);
        pending.add(later);
        pendingSince.put(later, Time.time);
    }

    /**
     * A bridge placed by another tool (FD's auto drill placer): no vanilla auto link to it, and once it is built
     * it is linked to {@code next} if its plan config did not do that (-1: the end of the chain).
     */
    public static void manageBridge(int pos, int next){
        noAutoLink.add(pos);
        if(next != -1){
            managedLinks.put(pos, next);
            managedSince.put(pos, Time.time);
        }
    }

    /** Called when a bridge is placed: true if it must keep only the link from its plan. */
    public static boolean skipAutoLink(Tile tile){
        return noAutoLink.remove(tile.pos());
    }

    private static void updatePending(){
        if((!pendingLinks.isEmpty() || managedLinks.size > 0) && state.isGame() && linkTimer.get(30f)){
            updateLinks();
            updateManaged();
        }
        if(pending.isEmpty() || !state.isGame() || player.unit() == null) return;

        for(int i = pending.size - 1; i >= 0; i--){
            BuildPlan plan = pending.get(i);
            Tile tile = plan.tile();
            boolean expired = Time.time - pendingSince.get(plan, Time.time) > pendingTimeout;
            if(tile == null || expired || tile.block() == plan.block){
                pending.remove(i);
                pendingSince.remove(plan, 0f);
            }else if(tile.build == null && player.unit().canBuild()){
                player.unit().addBuild(plan);
                pending.remove(i);
                pendingSince.remove(plan, 0f);
            }
        }
    }

    private static void updateManaged(){
        IntSeq done = new IntSeq();
        for(var e : managedLinks.entries()){
            if(Time.time - managedSince.get(e.key, Time.time) > pendingTimeout){
                done.add(e.key);
                continue;
            }
            Building build = world.build(e.key);
            if(!(build instanceof ItemBridge.ItemBridgeBuild bridge) || build.team != player.team()) continue;
            if(bridge.link != e.value) ClientVars.configs.add(new ConfigRequest(build, e.value));
            done.add(e.key);
        }
        for(int i = 0; i < done.size; i++){
            managedLinks.remove(done.get(i), 0);
            managedSince.remove(done.get(i), 0f);
        }
    }

    /** Links each generated power node to its phase bridges as soon as both are built. */
    private static void updateLinks(){
        for(int i = pendingLinks.size - 1; i >= 0; i--){
            NodeLinks links = pendingLinks.get(i);
            if(Time.time - links.since > pendingTimeout){
                pendingLinks.remove(i);
                continue;
            }

            Building node = world.build(links.pos);
            if(!(node instanceof PowerNode.PowerNodeBuild) || node.team != player.team()) continue;

            for(int j = links.targets.size - 1; j >= 0; j--){
                Building target = world.build(links.targets.get(j));
                // wait until the target itself is built (an old bridge conveyor under a phase bridge plan has no power module)
                if(target == null || target.power == null || target instanceof ConstructBlock.ConstructBuild || target.team != player.team()) continue;
                if(!node.power.links.contains(target.pos()) && !target.power.links.contains(node.pos())){
                    ClientVars.configs.add(new ConfigRequest(node, target.pos()));
                }
                links.targets.removeIndex(j);
            }

            if(links.targets.size == 0) pendingLinks.remove(i);
        }
    }
}
