package com.dristmechanic.dristmechanic.entity;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.navigation.GroundPathNavigation;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.PriorityQueue;

/**
 * Единая навигация ботов: A* поиск, движение, прицеливание и ломание блоков в одном графе.
 * Стоимость ребра = реальное время (ходьба + ломание рукой по формуле игрока).
 * Без прыжков/паркура/установки блоков. Хитбоксы учитываются (footprint fw x fw, высота fh).
 *
 * Ключевые инварианты (исправляют "в симуляции ок, в игре петляет"):
 *  1) goalPos всегда равен реальному последнему поисковому(goal) — единый источник правды.
 *  2) REUSE пути только если путь ведёт именно к запрошенной клетке (pathGoal), а не просто к trackedCell.
 *  3) Собственное ломание блока НЕ вызывает полный репас: клетки плана отфильтрованы в shouldRecomputePath,
 *     ванильный ServerLevel-хук больше не сбрасывает прогресс после каждого сломанного блока.
 *  4) Шаги валидируются лениво каждый тик; репас только когда текущий шаг реально сломан.
 *  5) Ломаем минимальный набор клеток (как Baritone): горизонталь — fh слоёв, слой над головой —
 *     только при неполной опоре; опорный блок назначения никогда не ломается.
 *  6) Ломание — только боевой/рабочий контекст (canBreak): трекинг цели или mob.isAggressive()
 *     (SmartMelee/рейды/RemoveCropGoal ставят его в start()). Мирная прогулка — walk-only A*.
 */
public class BotNavigation extends GroundPathNavigation {

    // ===================== ОТЛАДКА =====================
    public static boolean DEBUG = false;
    private static final Logger LOG = LoggerFactory.getLogger("DristBotNav");

    private int cSearch, cSearchFail, cBuild, cSteps, cBroken, cRepath, cStuckReset, cShouldRecompute, cDigStall, cWalkStall;
    private int walkStall, digStall, lastLoggedStep = -1;
    private long lastSummary;

    private String tag() { return mob.getClass().getSimpleName() + "#" + mob.getId(); }
    private void dbg(String fmt, Object... a) { if (DEBUG) LOG.info("[" + tag() + "] " + fmt, a); }

    private void dumpNow(String reason) {
        if (!DEBUG) return;
        StringBuilder sb = new StringBuilder();
        sb.append("DUMP reason=").append(reason)
                .append(" pos=").append(fmt(mob.position())).append(" onGround=").append(mob.onGround())
                .append(" yRot=").append(f1(mob.getYRot())).append(" xRot=").append(f1(mob.getXRot()))
                .append(" headYaw=").append(f1(mob.getYHeadRot())).append(" bodyYaw=").append(f1(mob.yBodyRot))
                .append(" speedMod=").append(f2(speedModifier)).append(" moveSpeed=").append(f3(mob.getAttributeValue(Attributes.MOVEMENT_SPEED)))
                .append(" stepH=").append(f2(mob.getAttributeValue(Attributes.STEP_HEIGHT)))
                .append(" fw=").append(fw).append(" fh=").append(fh)
                .append(" eyeY=").append(f2(mob.getEyeY()));
        if (path != null) sb.append(" | path nodes=").append(path.getNodeCount()).append(" nextIdx=").append(path.getNextNodeIndex())
                .append(" canReach=").append(path.canReach()).append(" target=").append(path.getTarget()).append(" done=").append(path.isDone());
        else sb.append(" | path=null");
        sb.append(" | stepIndex=").append(stepIndex).append("/").append(steps.size());
        if (stepIndex < steps.size()) {
            Step s = steps.get(stepIndex);
            sb.append(" curStep dest=").append(s.x).append(",").append(s.y).append(",").append(s.z).append(" clearCells=").append(s.clear.length);
            sb.append(" stepValid=").append(stepValid(s)).append(" hasSolid=").append(hasSolid(s));
            sb.append(" support=").append(f2(maxSupport(s.x, s.y - 1, s.z, null)));
        }
        sb.append(" | digTarget=").append(digTarget).append(" digTicks=").append(digTicks).append("/").append(digRequired).append(" stage=").append(lastStage);
        if (mob instanceof AnimatedAttacker aa) sb.append(" aa.breaking=").append(aa.getBreakingBlock()).append(" aa.attacking=").append(aa.isAttackingState()).append(" aa.ticks=").append(aa.getAttackTicks());
        sb.append(" | stuck=").append(stuckTicks).append(" walkStall=").append(walkStall).append(" digStall=").append(digStall);
        long now = level.getGameTime();
        sb.append(" failUntil=").append(failUntil).append(" lastRepath=").append(lastRepath).append(" now=").append(now);
        sb.append(" | goalPos=").append(goalPos).append(" acc=").append(goalAccuracy).append(" tracked=").append(tracked == null ? "null" : tracked.blockPosition());
        LOG.info("[" + tag() + "] " + sb);
    }
    private static String fmt(Vec3 v) { return f2(v.x) + "," + f2(v.y) + "," + f2(v.z); }
    private static String f1(float v) { return String.format("%.1f", v); }
    private static String f2(double v) { return String.format("%.2f", v); }
    private static String f3(double v) { return String.format("%.3f", v); }

    // ===================== константы / поля =====================
    private static final int AIR = 0, WATER = 1, GROUND = 2, SOLID = 3, DANGER = 4, LAVA = 5, MAGMA = 6;
    private static final int UNBREAKABLE = 8191;
    private static final double REACH = 4.5;
    private static final double SPEED_FACTOR = 0.5;
    private static final int[][] DIRS = {{1,0},{1,1},{0,1},{-1,1},{-1,0},{-1,-1},{0,-1},{1,-1}};

    private final int fw, fh;
    private double breakSpeed = 1.0;

    private List<Step> steps = new ArrayList<>();
    private int stepIndex;
    private BlockPos goalPos, pathGoal;
    private int goalAccuracy;
    @Nullable private Entity tracked;
    private BlockPos trackedCell;
    /** Все клетки, которые план предполагает пустыми (включая запланированное ломание). */
    private final LongOpenHashSet plannedCells = new LongOpenHashSet();

    private long lastRepath, failUntil;
    private int stuckTicks, digTicks, digRequired, lastStage = -1;
    @Nullable private BlockPos digTarget;
    private Vec3 lastPos = Vec3.ZERO;
    private int minX, minY, minZ, maxX, maxY, maxZ;

    public BotNavigation(Mob mob, Level level) {
        super(mob, level);
        this.fw = Math.max(1, Mth.ceil(mob.getBbWidth()));
        this.fh = Math.max(1, Mth.ceil(mob.getBbHeight()));
        dbg("INIT fw={} fh={} bb={}x{} pos={}", fw, fh, f2(mob.getBbWidth()), f2(mob.getBbHeight()), fmt(mob.position()));
    }

    public void setBreakSpeed(double v) { this.breakSpeed = Math.max(0.05, v); }

    /** Ломание разрешено только в бою/работе: трекинг живой цели или aggressive
     *  (SmartMelee/MoveToRaidCenter/RemoveCropGoal ставят его в start(), прогулка — никогда). */
    private boolean canBreak() { return tracked != null || mob.isAggressive(); }

    // ======================= совместимость с PathNavigation =======================

    @Override protected Vec3 getTempMobPos() { return new Vec3(mob.getX(), mob.getY(), mob.getZ()); }
    @Override protected boolean canUpdatePath() { return !mob.isPassenger(); }
    @Override protected void trimPath() { }

    @Override public boolean isStableDestination(BlockPos pos) {
        return supportTop(info(pos.getX(), pos.getY() - 1, pos.getZ(), null)) >= 0;
    }

    @Nullable @Override public Path createPath(Entity target, int accuracy) {
        BlockPos cell = target.blockPosition();
        if (path != null && !path.isDone() && cell.equals(trackedCell) && cell.equals(pathGoal) && currentStepValid()) {
            this.tracked = target;
            dbg("createPath(Entity) REUSE cell={}", cell);
            return path;
        }
        dbg("createPath(Entity) target={} cell={} acc={}", cell, cell, accuracy);
        // Трекинг ставим ДО поиска: от него зависит режим ломания (canBreak).
        this.tracked = target; this.trackedCell = cell;
        return pathTo(cell, accuracy);
    }

    @Override public boolean moveTo(Entity target, double speed) {
        Path p = createPath(target, 0);
        boolean ok = p != null && moveTo(p, speed);
        dbg("moveTo(Entity) target={} speed={} -> {}", target.blockPosition(), f2(speed), ok);
        return ok;
    }

    @Nullable @Override public Path createPath(BlockPos pos, int accuracy) {
        if (level.isClientSide) return null;
        // Статическая цель: трекинг сущности не должен перехватывать путь.
        this.tracked = null; this.trackedCell = null;
        return pathTo(pos, accuracy);
    }

    private Path pathTo(BlockPos pos, int accuracy) {
        long now = level.getGameTime();
        if (path != null && !path.isDone() && pos.equals(pathGoal) && currentStepValid()) {
            this.goalPos = pos; this.goalAccuracy = accuracy;
            dbg("createPath REUSE pos={} acc={}", pos, accuracy);
            return path;
        }
        this.goalPos = pos; this.goalAccuracy = accuracy;
        if (now < failUntil) { dbg("createPath BLOCKED failUntil={} now={} pos={}", failUntil, now, pos); return null; }
        if (now - lastRepath < 10 && path != null && !path.isDone()) {
            dbg("createPath THROTTLE pos={}", pos);
            return pos.equals(pathGoal) ? path : null;
        }
        Path p = search(pos, accuracy);
        lastRepath = now;
        if (p == null) { failUntil = now + 40; dbg("createPath NULL pos={} acc={} (failUntil={})", pos, accuracy, failUntil); return null; }
        dbg("createPath OK pos={} acc={} nodes={} steps={}", pos, accuracy, p.getNodeCount(), steps.size());
        return p;
    }

    @Override public void recomputePath() {
        if (goalPos == null) return;
        repath(level.getGameTime());
    }

    @Override public boolean shouldRecomputePath(BlockPos pos) {
        if (path == null || path.isDone()) return false;
        // Клетки плана (в т.ч. наше собственное ломание) исполняются пошагово:
        // ломание -> digTick, препятствие/лава/опора -> stepValid -> repath. Полный репас не нужен.
        if (plannedCells.contains(pos.asLong())) return false;
        if (pos.getX() >= minX && pos.getX() <= maxX && pos.getY() >= minY && pos.getY() <= maxY
                && pos.getZ() >= minZ && pos.getZ() <= maxZ) {
            cShouldRecompute++;
            if (DEBUG && cShouldRecompute % 20 == 1) dbg("shouldRecompute HIT#{} pos={} (bbox {}..{} / {}..{} / {}..{})", cShouldRecompute, pos, minX, maxX, minY, maxY, minZ, maxZ);
            return true;
        }
        return false;
    }

    @Override public void stop() {
        dbg("STOP (stepsDone={} broken={})", cSteps, cBroken);
        cancelDig();
        steps = new ArrayList<>(); stepIndex = 0;
        plannedCells.clear();
        tracked = null; trackedCell = null;
        goalPos = null; pathGoal = null; failUntil = 0;
        super.stop();
    }

    // ======================= поиск пути (A*) =======================

    private static final class SNode {
        final int x, y, z; final long key;
        double g, f; SNode parent; long[] breaks; LongOpenHashSet cum; boolean closed;
        SNode(int x, int y, int z) { this.x = x; this.y = y; this.z = z; this.key = BlockPos.asLong(x, y, z); }
    }
    private static final class Step {
        final int x, y, z; final long[] clear;
        Step(int x, int y, int z, long[] clear) { this.x = x; this.y = y; this.z = z; this.clear = clear; }
    }
    private static final class Move {
        final int x, y, z; final long key; final double cost; final long[] breaks;
        Move(int x, int y, int z, double c, long[] b) { this.x = x; this.y = y; this.z = z; this.key = BlockPos.asLong(x, y, z); this.cost = c; this.breaks = b; }
    }

    @Nullable private Path search(BlockPos goal, int accuracy) {
        long t0 = System.nanoTime();
        cSearch++;
        // Единый источник правды: любой поиск фиксирует реальную цель.
        this.goalPos = goal; this.goalAccuracy = accuracy;
        int[] s = startCell();
        if (s == null) { cSearchFail++; dbg("SEARCH start=null pos={} onGround={} -> NULL", fmt(mob.position()), mob.onGround()); return null; }
        if (Math.abs(s[0]-goal.getX()) + Math.abs(s[1]-goal.getY()) + Math.abs(s[2]-goal.getZ()) <= accuracy) {
            dbg("SEARCH already-at-goal start={} goal={} acc={}", s, goal, accuracy); return null;
        }
        double walk = walkCost();
        int range = (int) mob.getAttributeBaseValue(Attributes.FOLLOW_RANGE);
        int maxExp = Mth.clamp(range * range * 4, 512, 8192);
        int rl = range + 8;
        Long2IntOpenHashMap cache = new Long2IntOpenHashMap(1024);
        Long2ObjectOpenHashMap<SNode> nodes = new Long2ObjectOpenHashMap<>();
        PriorityQueue<SNode> open = new PriorityQueue<>((a, b) -> a.f != b.f ? Double.compare(a.f, b.f) : Double.compare(b.g, a.g));
        SNode start = new SNode(s[0], s[1], s[2]);
        start.g = 0; start.cum = new LongOpenHashSet(); start.f = h(start, goal, walk);
        nodes.put(start.key, start); open.add(start);
        SNode best = start; double bestH = start.f;
        int exp = 0;
        while (!open.isEmpty() && exp < maxExp) {
            SNode cur = open.poll();
            if (cur.closed) continue;
            cur.closed = true; exp++;
            double hh = h(cur, goal, walk);
            if (hh < bestH) { bestH = hh; best = cur; }
            if (Math.abs(cur.x-goal.getX()) + Math.abs(cur.y-goal.getY()) + Math.abs(cur.z-goal.getZ()) <= accuracy) {
                Path p = build(start, cur, goal, true);
                dbg("SEARCH REACHED start={} goal={} acc={} exp={}/{} cost={}t nodes={} steps={} ms={}",
                        s, goal, accuracy, exp, maxExp, f1((float)cur.g), p.getNodeCount(), steps.size(), f2((System.nanoTime()-t0)/1e6));
                return p;
            }
            if (Math.abs(cur.x-s[0]) > rl || Math.abs(cur.z-s[2]) > rl || Math.abs(cur.y-s[1]) > rl) continue;
            for (Move m : moves(cur, cache, walk)) {
                SNode n = nodes.get(m.key);
                if (n == null) { n = new SNode(m.x, m.y, m.z); nodes.put(m.key, n); }
                if (n.closed) continue;
                double ng = cur.g + m.cost;
                if (ng < n.g - 1e-9 || (n.parent == null && n != start)) {
                    n.g = ng; n.parent = cur; n.breaks = m.breaks;
                    if (m.breaks.length == 0) n.cum = cur.cum;
                    else { n.cum = new LongOpenHashSet(cur.cum); for (long b : m.breaks) n.cum.add(b); }
                    n.f = ng + h(n, goal, walk);
                    open.add(n);
                }
            }
        }
        if (best != start) {
            Path p = build(start, best, goal, false);
            cSearchFail++;
            dbg("SEARCH PARTIAL start={} goal={} exp={}/{} bestH={} cost={}t nodes={} ms={} (цель недостижима/бюджет)",
                    s, goal, exp, maxExp, f2(bestH), f1((float)best.g), p.getNodeCount(), f2((System.nanoTime()-t0)/1e6));
            return p;
        }
        cSearchFail++;
        dbg("SEARCH NULL start={} goal={} exp={}/{} bestH={} ms={} (нет прогресса)", s, goal, exp, maxExp, f2(bestH), f2((System.nanoTime()-t0)/1e6));
        return null;
    }

    private double h(SNode n, BlockPos g, double walk) {
        int dx = Math.abs(n.x-g.getX()), dz = Math.abs(n.z-g.getZ()), dy = Math.abs(n.y-g.getY());
        return walk * (Math.max(dx, dz) + 0.41421356 * Math.min(dx, dz) + dy);
    }
    private double walkCost() {
        double sp = mob.getAttributeValue(Attributes.MOVEMENT_SPEED) * Math.max(0.1, speedModifier);
        return 1.0 / Math.max(0.02, sp * SPEED_FACTOR);
    }

    private Path build(SNode start, SNode end, BlockPos goal, boolean reached) {
        cBuild++;
        List<SNode> chain = new ArrayList<>();
        for (SNode n = end; n != null; n = n.parent) chain.add(n);
        List<Node> pn = new ArrayList<>(); List<Step> st = new ArrayList<>();
        minX = minY = minZ = Integer.MAX_VALUE; maxX = maxY = maxZ = Integer.MIN_VALUE;
        for (int i = chain.size() - 1; i >= 0; i--) {
            SNode n = chain.get(i);
            Node node = new Node(n.x, n.y, n.z); node.type = PathType.WALKABLE; pn.add(node);
            minX = Math.min(minX, n.x); maxX = Math.max(maxX, n.x + fw);
            minY = Math.min(minY, n.y - 1); maxY = Math.max(maxY, n.y + fh);
            minZ = Math.min(minZ, n.z); maxZ = Math.max(maxZ, n.z + fw);
            if (i < chain.size() - 1) st.add(new Step(n.x, n.y, n.z, clearCells(chain.get(i + 1), n)));
        }
        this.steps = st; this.stepIndex = 0; this.pathGoal = goal;
        plannedCells.clear();
        for (Step step : st) for (long k : step.clear) plannedCells.add(k);
        walkStall = 0; digStall = 0; lastLoggedStep = -1;
        Path p = new Path(pn, goal, reached);
        this.path = p;
        return p;
    }

    // Минимальный набор клеток под ломание — как в Baritone (MovementTraverse ломает ровно 2 блока,
    // MovementAscend/Descend — 3). Лишний слой над головой (y+fh) нужен ТОЛЬКО при неполной опоре
    // (полублок), ровно как проверяет standable. Опорный блок назначения (n.y-1) никогда не ломается.
    private long[] clearCells(SNode prev, SNode n) {
        LongOpenHashSet set = new LongOpenHashSet();
        int dx = Integer.signum(n.x-prev.x), dz = Integer.signum(n.z-prev.z), dy = n.y-prev.y;
        if (dy == 1) {
            boolean headroom = maxSupport(n.x, n.y-1, n.z, null) < 0.999;
            for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++) {
                for (int fy = 0; fy < fh; fy++) set.add(BlockPos.asLong(n.x+fx, n.y+fy, n.z+fz));
                set.add(BlockPos.asLong(prev.x+fx, prev.y+fh, prev.z+fz));
                if (headroom) set.add(BlockPos.asLong(n.x+fx, n.y+fh, n.z+fz));
            }
        } else if (dy < 0 && (dx != 0 || dz != 0)) {
            for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++)
                for (int fy = 0; fy < -dy + fh; fy++) set.add(BlockPos.asLong(n.x+fx, n.y+fy, n.z+fz));
        } else if (dy == 0 && (dx != 0 || dz != 0)) {
            int layers = fh + (maxSupport(n.x, n.y-1, n.z, null) < 0.999 ? 1 : 0);
            for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++)
                for (int fy = 0; fy < layers; fy++) set.add(BlockPos.asLong(n.x+fx, n.y+fy, n.z+fz));
        } else if (dy == -1 && dx == 0 && dz == 0) {
            // Копаем вниз: ломаем пол под ногами (n.y), а НЕ новую опору (n.y-1).
            for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++)
                for (int fy = 0; fy < fh; fy++) set.add(BlockPos.asLong(n.x+fx, n.y+fy, n.z+fz));
        }
        return set.toLongArray();
    }

    // ======================= генерация ходов =======================

    private List<Move> moves(SNode cur, Long2IntOpenHashMap cache, double walk) {
        List<Move> out = new ArrayList<>(24);
        boolean breakOk = canBreak();
        int x = cur.x, y = cur.y, z = cur.z;
        double[] eye = eye(cur, cache);
        int step = (int) Math.floor(mob.getAttributeValue(Attributes.STEP_HEIGHT));
        int maxDrop = Math.max(1, (int) Math.floor(mob.getAttributeValue(Attributes.SAFE_FALL_DISTANCE)));
        for (int[] d : DIRS) {
            int nx = x + d[0], nz = z + d[1]; boolean diag = d[0] != 0 && d[1] != 0;
            double base = walk * (diag ? 1.41421356 : 1.0);
            if (diag && (!bodyClear(x+d[0], y, z, cur.cum, cache) || !bodyClear(x, y, z+d[1], cur.cum, cache))) continue;
            double[] sw = standable(nx, y, nz, cur.cum, cache);
            if (sw != null) out.add(new Move(nx, y, nz, base + (sw[1] > 0 ? 15 : 0), new long[0]));
            if (step >= 1) {
                boolean okd = !diag || (standable(x+d[0], y, z, cur.cum, cache) != null && standable(x, y, z+d[1], cur.cum, cache) != null);
                if (okd) {
                    double[] su = standable(nx, y+1, nz, cur.cum, cache);
                    if (su != null && bodyClear(x, y+fh, z, cur.cum, cache))
                        out.add(new Move(nx, y+1, nz, base + 3 + (su[1] > 0 ? 15 : 0), new long[0]));
                    else if (breakOk && supAny(nx, y, nz, cur.cum, cache)) {
                        long[] br = collectBreaks(ascendCells(x, y, z, nx, nz), eye, cur.cum, cache);
                        if (br != null && br.length > 0) out.add(new Move(nx, y+1, nz, base + 3 + breakCost(br, cur.cum, cache), br));
                    }
                }
            }
            for (int dd = 1; dd <= maxDrop; dd++) {
                int ny = y - dd;
                double[] sd = standable(nx, ny, nz, cur.cum, cache);
                long[] shaft = shaftCells(nx, ny, nz, dd);
                if (sd != null && allClear(shaft, cur.cum, cache))
                    out.add(new Move(nx, ny, nz, base + 4 + 2*dd + (sd[1] > 0 ? 15 : 0), new long[0]));
                else if (breakOk && supAny(nx, ny-1, nz, cur.cum, cache)) {
                    long[] br = collectBreaks(shaft, eye, cur.cum, cache);
                    if (br != null && br.length > 0) out.add(new Move(nx, ny, nz, base + 4 + 2*dd + breakCost(br, cur.cum, cache), br));
                }
            }
            if (breakOk && sw == null && supAny(nx, y-1, nz, cur.cum, cache)) {
                boolean headroom = maxSupport(nx, y-1, nz, cur.cum) < 0.999;
                long[] br = collectBreaks(tunnelCells(nx, y, nz, headroom), eye, cur.cum, cache);
                if (br != null && br.length > 0) out.add(new Move(nx, y, nz, base + breakCost(br, cur.cum, cache), br));
            }
        }
        if (!breakOk) return out;
        long[] below = belowCells(x, y, z);
        LongOpenHashSet solids = new LongOpenHashSet(); boolean ok = true;
        for (long b : below) {
            int t = type(info(b, cur.cum, cache));
            if (t == GROUND || t == SOLID) {
                if (!breakable(b, cur.cum, cache) || lavaAdj(b, cur.cum, cache)) { ok = false; break; }
                solids.add(b);
            }
        }
        if (ok && !solids.isEmpty() && supAny(x, y-2, z, cur.cum, cache) && !dangerBelow(x, y-2, z, cur.cum, cache)) {
            long[] br = collectBreaks(solids.toLongArray(), eye, cur.cum, cache);
            if (br != null && br.length > 0) out.add(new Move(x, y-1, z, 6 + breakCost(br, cur.cum, cache), br));
        }
        return out;
    }

    private long[] ascendCells(int x, int y, int z, int nx, int nz) {
        LongOpenHashSet s = new LongOpenHashSet();
        boolean headroom = maxSupport(nx, y, nz, null) < 0.999;
        for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++) {
            for (int fy = 0; fy < fh; fy++) s.add(BlockPos.asLong(nx+fx, y+1+fy, nz+fz));
            s.add(BlockPos.asLong(x+fx, y+fh, z+fz));
            if (headroom) s.add(BlockPos.asLong(nx+fx, y+1+fh, nz+fz));
        }
        return s.toLongArray();
    }
    private long[] shaftCells(int nx, int ny, int nz, int d) {
        LongOpenHashSet s = new LongOpenHashSet();
        for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++)
            for (int fy = 0; fy < d+fh; fy++) s.add(BlockPos.asLong(nx+fx, ny+fy, nz+fz));
        return s.toLongArray();
    }
    private long[] tunnelCells(int nx, int y, int nz, boolean headroom) {
        LongOpenHashSet s = new LongOpenHashSet();
        int layers = fh + (headroom ? 1 : 0);
        for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++)
            for (int fy = 0; fy < layers; fy++) s.add(BlockPos.asLong(nx+fx, y+fy, nz+fz));
        return s.toLongArray();
    }
    private long[] belowCells(int x, int y, int z) {
        long[] a = new long[fw*fw]; int i = 0;
        for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++) a[i++] = BlockPos.asLong(x+fx, y-1, z+fz);
        return a;
    }

    // ======================= работа с клетками =======================

    private int info(int x, int y, int z, @Nullable LongOpenHashSet cum) { return info(BlockPos.asLong(x, y, z), cum); }
    private int info(long key, @Nullable LongOpenHashSet cum) {
        if (cum != null && cum.contains(key)) return AIR;
        return classify(key);
    }
    private int info(long key, @Nullable LongOpenHashSet cum, @Nullable Long2IntOpenHashMap cache) {
        if (cum != null && cum.contains(key)) return AIR;
        if (cache == null) return classify(key);
        int v = cache.getOrDefault(key, Integer.MIN_VALUE);
        if (v == Integer.MIN_VALUE) { v = classify(key); cache.put(key, v); }
        return v;
    }
    private int info(int x, int y, int z, LongOpenHashSet cum, Long2IntOpenHashMap c) { return info(BlockPos.asLong(x, y, z), cum, c); }

    private int classify(long key) {
        BlockPos p = BlockPos.of(key);
        if (!level.isLoaded(p)) return SOLID | (UNBREAKABLE << 3);
        BlockState st = level.getBlockState(p);
        if (st.isAir()) return AIR;
        if (st.getFluidState().is(FluidTags.LAVA)) return LAVA;
        if (st.is(BlockTags.FIRE) || st.is(Blocks.CACTUS) || st.is(Blocks.WITHER_ROSE)
                || st.is(Blocks.LAVA_CAULDRON) || st.is(Blocks.CAMPFIRE) || st.is(Blocks.SOUL_CAMPFIRE)) return DANGER;
        int bt = breakTicks(st, p);
        if (st.is(Blocks.MAGMA_BLOCK)) return MAGMA | (bt << 3) | (255 << 16) | (1 << 24);
        var shape = st.getCollisionShape(level, p);
        if (shape.isEmpty()) return st.getFluidState().is(FluidTags.WATER) ? WATER : AIR;
        double top = shape.max(Direction.Axis.Y), min = shape.min(Direction.Axis.Y);
        int type = (min <= 1e-4 && top <= 1.0001) ? GROUND : SOLID;
        int t8 = Mth.clamp((int) Math.round(Math.min(top, 1.0) * 255), 0, 255);
        int full = (top >= 0.999 && top <= 1.001) ? 1 : 0;
        return type | (bt << 3) | (t8 << 16) | (full << 24);
    }
    private int breakTicks(BlockState st, BlockPos p) {
        float hard = st.getDestroySpeed(level, p);
        if (hard < 0) return UNBREAKABLE;
        if (hard == 0) return 1;
        int div = st.requiresCorrectToolForDrops() ? 100 : 30;
        return Mth.clamp((int) Math.ceil(hard * div / breakSpeed), 1, UNBREAKABLE - 1);
    }
    private static int type(int i) { return i & 7; }
    private static int bt(int i) { return (i >> 3) & 8191; }
    private static double top(int i) { return ((i >> 16) & 255) / 255.0; }
    private static boolean full(int i) { return ((i >> 24) & 1) != 0; }
    private static boolean clear(int i) { int t = type(i); return t == AIR || t == WATER; }
    private double supportTop(int i) { int t = type(i); if (t == GROUND) return top(i); if (t == SOLID && full(i)) return 1.0; return -1; }
    private boolean breakable(long k, LongOpenHashSet cum, Long2IntOpenHashMap c) { int i = info(k, cum, c); int t = type(i); return (t == GROUND || t == SOLID) && bt(i) < UNBREAKABLE; }
    private boolean breakable(long k, LongOpenHashSet cum) { return breakable(k, cum, null); }

    private boolean bodyClear(int x, int y, int z, LongOpenHashSet cum, Long2IntOpenHashMap c) {
        for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++) for (int fy = 0; fy < fh; fy++)
            if (!clear(info(x+fx, y+fy, z+fz, cum, c))) return false;
        return true;
    }
    private boolean allClear(long[] cells, LongOpenHashSet cum, Long2IntOpenHashMap c) {
        for (long k : cells) if (!clear(info(k, cum, c))) return false; return true;
    }
    private boolean supAny(int x, int y, int z, LongOpenHashSet cum, Long2IntOpenHashMap c) {
        for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++)
            if (supportTop(info(x+fx, y, z+fz, cum, c)) >= 0) return true;
        return false;
    }
    private double maxSupport(int x, int y, int z, LongOpenHashSet cum) {
        double m = -1;
        for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++) m = Math.max(m, supportTop(info(x+fx, y, z+fz, cum)));
        return m;
    }
    private boolean dangerBelow(int x, int y, int z, LongOpenHashSet cum, Long2IntOpenHashMap c) {
        for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++) { int t = type(info(x+fx, y, z+fz, cum, c)); if (t == LAVA || t == DANGER || t == MAGMA) return true; }
        return false;
    }
    private boolean lavaAdj(long k, LongOpenHashSet cum, Long2IntOpenHashMap c) {
        BlockPos p = BlockPos.of(k);
        int[][] n = {{1,0,0},{-1,0,0},{0,0,1},{0,0,-1},{0,1,0}};
        for (int[] o : n) if (type(info(p.getX()+o[0], p.getY()+o[1], p.getZ()+o[2], cum, c)) == LAVA) return true;
        return false;
    }
    private boolean lavaAdj(long k, LongOpenHashSet cum) { return lavaAdj(k, cum, null); }

    @Nullable private double[] standable(int x, int y, int z, LongOpenHashSet cum, Long2IntOpenHashMap c) {
        double gtop = -1; boolean water = false, any = false;
        for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++) {
            int bi = info(x+fx, y-1, z+fz, cum, c);
            double st = supportTop(bi);
            if (st >= 0) { any = true; if (type(bi) == MAGMA) return null; gtop = Math.max(gtop, st); }
            for (int fy = 0; fy < fh; fy++) {
                int i = info(x+fx, y+fy, z+fz, cum, c);
                if (!clear(i)) return null;
                if (fy == 0 && type(i) == WATER) water = true;
            }
        }
        if (!any) return null;
        if (gtop < 0.999) for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++)
            if (!clear(info(x+fx, y+fh, z+fz, cum, c))) return null;
        return new double[]{gtop, water ? 1 : 0};
    }

    private double[] eye(SNode n, Long2IntOpenHashMap c) {
        double[] s = standable(n.x, n.y, n.z, n.cum, c);
        double gy = n.y - 1 + (s != null ? s[0] : 1.0);
        return new double[]{n.x + fw/2.0, gy + mob.getEyeHeight(), n.z + fw/2.0};
    }

    @Nullable private long[] collectBreaks(long[] cells, double[] eye, LongOpenHashSet cum, Long2IntOpenHashMap c) {
        LongOpenHashSet cand = new LongOpenHashSet();
        for (long k : cells) {
            int i = info(k, cum, c); int t = type(i);
            if (t == AIR || t == WATER) continue;
            if (t == DANGER || t == LAVA || t == MAGMA || bt(i) >= UNBREAKABLE) return null;
            if (lavaAdj(k, cum, c)) return null;
            BlockPos p = BlockPos.of(k);
            double dx = p.getX()+0.5-eye[0], dy = p.getY()+0.5-eye[1], dz = p.getZ()+0.5-eye[2];
            if (dx*dx + dy*dy + dz*dz > REACH*REACH) return null;
            cand.add(k);
        }
        if (cand.isEmpty()) return new long[0];
        for (long k : cand) if (!rayClear(eye, BlockPos.of(k), cand, cum, c)) return null;
        return cand.toLongArray();
    }
    private double breakCost(long[] br, LongOpenHashSet cum, Long2IntOpenHashMap c) {
        double cost = 0;
        for (long k : br) {
            cost += bt(info(k, cum, c)) + 5;
            BlockPos p = BlockPos.of(k);
            int[][] n = {{1,0,0},{-1,0,0},{0,0,1},{0,0,-1},{0,1,0}};
            for (int[] o : n) if (type(info(p.getX()+o[0], p.getY()+o[1], p.getZ()+o[2], cum, c)) == WATER) cost += 20;
            int above = info(p.getX(), p.getY()+1, p.getZ(), cum, c);
            if (bt(above) < UNBREAKABLE && level.getBlockState(p.above()).getBlock() instanceof FallingBlock) cost += bt(above);
        }
        return cost;
    }

    private boolean rayClear(double[] eye, BlockPos target, LongOpenHashSet breakSet, LongOpenHashSet cum, Long2IntOpenHashMap c) {
        double ex = eye[0], ey = eye[1], ez = eye[2];
        double dx = target.getX()+0.5-ex, dy = target.getY()+0.5-ey, dz = target.getZ()+0.5-ez;
        int x = Mth.floor(ex), y = Mth.floor(ey), z = Mth.floor(ez);
        int sx = dx > 0 ? 1 : -1, sy = dy > 0 ? 1 : -1, sz = dz > 0 ? 1 : -1;
        double tdx = Math.abs(1/dx), tdy = Math.abs(1/dy), tdz = Math.abs(1/dz);
        double tmx = dx == 0 ? Double.MAX_VALUE : (sx > 0 ? x+1-ex : ex-x) * tdx;
        double tmy = dy == 0 ? Double.MAX_VALUE : (sy > 0 ? y+1-ey : ey-y) * tdy;
        double tmz = dz == 0 ? Double.MAX_VALUE : (sz > 0 ? z+1-ez : ez-z) * tdz;
        for (int i = 0; i < 64; i++) {
            if (x == target.getX() && y == target.getY() && z == target.getZ()) return true;
            long k = BlockPos.asLong(x, y, z);
            if (!breakSet.contains(k) && !clear(info(k, cum, c))) return false;
            if (tmx < tmy && tmx < tmz) { x += sx; tmx += tdx; }
            else if (tmy < tmz) { y += sy; tmy += tdy; }
            else { z += sz; tmz += tdz; }
        }
        return true;
    }

    private int[] startCell() {
        int ax = Mth.floor(mob.getX() - fw/2.0 + 0.5), az = Mth.floor(mob.getZ() - fw/2.0 + 0.5);
        int ay = Mth.floor(mob.getY() + 0.5);
        for (int o : new int[]{0, -1, 1, -2, -3}) {
            if (standable(ax, ay+o, az, null, null) != null) {
                dbg("STARTCELL pos={} anchor={},{},{} dy={} -> OK", fmt(mob.position()), ax, ay, az, o);
                return new int[]{ax, ay+o, az};
            }
        }
        boolean g = mob.onGround();
        dbg("STARTCELL pos={} anchor={},{},{} none-standable onGround={} -> {}", fmt(mob.position()), ax, ay, az, g, g ? "fallback" : "NULL");
        return g ? new int[]{ax, ay, az} : null;
    }

    // ======================= исполнение =======================

    @Override public void tick() {
        ++this.tick;
        if (level.isClientSide) return;
        long now = level.getGameTime();
        if (DEBUG && now - lastSummary >= 200) {
            lastSummary = now;
            dbg("SUMMARY searches={} fail={} builds={} stepsDone={} broken={} repaths={} stuckResets={} shouldRecompute={} digStalls={} walkStalls={} | path={} step={}/{} pos={}",
                    cSearch, cSearchFail, cBuild, cSteps, cBroken, cRepath, cStuckReset, cShouldRecompute, cDigStall, cWalkStall,
                    path == null ? "null" : (path.isDone() ? "done" : "active"), stepIndex, steps.size(), fmt(mob.position()));
        }
        if (path == null || path.isDone()) { cancelDig(); return; }
        if (tracked != null) {
            if (!tracked.isAlive() || tracked.isRemoved()) { dbg("tracked dead -> stop"); stop(); return; }
            if (now % 5 == 0 && now >= failUntil && !tracked.blockPosition().equals(trackedCell) && now - lastRepath >= 10) {
                dbg("tracked moved {} -> repath", tracked.blockPosition());
                trackedCell = tracked.blockPosition();
                Path p = search(trackedCell, 0); lastRepath = now;
                if (p == null) failUntil = now + 40;
            }
        }
        if (stepIndex >= steps.size()) return;
        Step s = steps.get(stepIndex);
        if (stepIndex != lastLoggedStep) {
            lastLoggedStep = stepIndex;
            dbg("STEP {} dest={},{},{} clearCells={} hasSolid={} support={}", stepIndex, s.x, s.y, s.z, s.clear.length, hasSolid(s), f2(maxSupport(s.x, s.y-1, s.z, null)));
        }
        if (!stepValid(s)) {
            dbg("REPATH reason=stepInvalid step={}", stepIndex);
            dumpNow("stepInvalid");
            // Не дрейфовать по старому wanted, пока репас заторможен.
            mob.getMoveControl().setWantedPosition(mob.getX(), mob.getY(), mob.getZ(), 0.0);
            repath(now);
            return;
        }
        if (hasSolid(s)) {
            if (!canBreak()) {
                // Мирный контекст, а в шаге твёрдый блок (поставили в путь / остаток боевого плана) — обходим, не копаем.
                mob.getMoveControl().setWantedPosition(mob.getX(), mob.getY(), mob.getZ(), 0.0);
                repath(now);
                return;
            }
            digTick(s); stuckTicks = 0; walkStall = 0;
        }
        else {
            walkTick(s); detectStuck(); digStall = 0;
            if (digTarget == null) {
                // Дрейф = горизонтальный уход от центра шага; перепад высот сюда не мешает (падения/шаги вверх).
                double ddx = mob.getX() - (s.x + fw/2.0), ddz = mob.getZ() - (s.z + fw/2.0);
                if (ddx*ddx + ddz*ddz > 9) {
                    dbg("REPATH reason=drift step={}", stepIndex);
                    repath(now);
                }
            }
        }
    }

    private void repath(long now) {
        cRepath++;
        if (now - lastRepath < 10 || goalPos == null) { dbg("repath skipped (throttle/no-goal) now={} last={}", now, lastRepath); return; }
        Path p = search(goalPos, goalAccuracy); lastRepath = now;
        if (p == null) { failUntil = now + 40; dbg("repath NULL -> stop"); stop(); }
    }
    private boolean hasSolid(Step s) {
        for (long k : s.clear) { int t = type(info(k, null)); if (t == GROUND || t == SOLID) return true; }
        return false;
    }
    private boolean stepValid(Step s) {
        if (!supAny(s.x, s.y-1, s.z, null, null)) return false;
        for (long k : s.clear) {
            int i = info(k, null); int t = type(i);
            if (t == LAVA || t == DANGER || t == MAGMA) return false;
            if ((t == GROUND || t == SOLID) && bt(i) >= UNBREAKABLE) return false;
        }
        return true;
    }
    private boolean currentStepValid() { return stepIndex < steps.size() && stepValid(steps.get(stepIndex)); }

    private void walkTick(Step s) {
        cancelDig();
        double cx = s.x + fw/2.0, cz = s.z + fw/2.0;
        double gy = s.y - 1 + Math.max(0.5, maxSupport(s.x, s.y-1, s.z, null));
        mob.getMoveControl().setWantedPosition(cx, gy, cz, speedModifier);
        double r = fw == 1 ? 0.3 : 0.2;
        double dx = mob.getX()-cx, dz = mob.getZ()-cz;
        boolean arrived = dx*dx + dz*dz < r*r && Math.abs(mob.getY()-gy) < 0.6;
        walkStall++;
        if (DEBUG && (walkStall % 20 == 1 || arrived)) {
            dbg("WALK step={} want={} gy={} pos={} dXZ={} dY={} r={} onGround={} arrived={} stall={}",
                    stepIndex, f2(cx)+","+f2(cz), f2(gy), fmt(mob.position()), f2(Math.hypot(dx,dz)), f2(Math.abs(mob.getY()-gy)), r, mob.onGround(), arrived, walkStall);
        }
        if (arrived) { path.advance(); stepIndex++; cSteps++; stuckTicks = 0; walkStall = 0; }
        else if (walkStall == 60) { cWalkStall++; dumpNow("walk-stall-60t"); }
    }

    private void detectStuck() {
        Vec3 p = mob.position();
        if (p.distanceToSqr(lastPos) < 0.0004) stuckTicks++; else stuckTicks = 0;
        lastPos = p;
        if (mob instanceof AnimatedAttacker aa) { aa.setStuckTicks(stuckTicks); aa.setLastPos(p); }
        if (stuckTicks > 40) { stuckTicks = 0; cStuckReset++; dbg("STUCK reset -> repath"); dumpNow("stuck-40t"); repath(level.getGameTime()); }
    }

    private void digTick(Step s) {
        if (mob instanceof AnimatedAttacker aa && digTarget != null && !digTarget.equals(aa.getBreakingBlock())) { digTarget = null; digTicks = 0; lastStage = -1; }
        Vec3 eye = new Vec3(mob.getX(), mob.getEyeY(), mob.getZ());
        BlockPos pick = null; double bestD = Double.MAX_VALUE;
        for (long k : s.clear) {
            int i = info(k, null); int t = type(i);
            if (t != GROUND && t != SOLID) continue;
            if (bt(i) >= UNBREAKABLE || lavaAdj(k, null)) { dbg("DIG cell unbreakable/lava {} -> repath", BlockPos.of(k)); repath(level.getGameTime()); return; }
            BlockPos p = BlockPos.of(k);
            Vec3 c = Vec3.atCenterOf(p);
            double d = eye.distanceToSqr(c);
            if (d > REACH*REACH || d >= bestD) continue;
            BlockHitResult hit = level.clip(new ClipContext(eye, c, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, mob));
            if (hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(p)) { bestD = d; pick = p; }
        }
        if (pick == null) { digStall++; if (digStall == 1 || digStall % 40 == 0) { dbg("DIG no-pick (reach/LOS) step={} stall={}", stepIndex, digStall); dumpNow("dig-no-pick"); } repath(level.getGameTime()); return; }
        if (!pick.equals(digTarget)) {
            cancelDig(); digTarget = pick; digTicks = 0; lastStage = -1; digStall = 0;
            digRequired = Math.max(1, bt(info(pick.asLong(), null)));
            if (mob instanceof AnimatedAttacker aa && mob instanceof PathfinderMob pm) aa.startBreakingBlock(pm, pick);
            dbg("DIG start target={} required={}t eye={}", pick, digRequired, fmt(eye));
        }
        Vec3 c = Vec3.atCenterOf(pick);
        double dx = c.x-mob.getX(), dz = c.z-mob.getZ();
        float yaw = (float) (Mth.atan2(dz, dx) * 180 / Math.PI) - 90;
        mob.setYRot(approach(mob.getYRot(), yaw, 20)); mob.yBodyRot = approach(mob.yBodyRot, yaw, 20);
        mob.getLookControl().setLookAt(c.x, c.y, c.z, 90, 90);
        boolean al = aligned(c);
        digStall++;
        if (DEBUG && (digTicks % 10 == 0 || digStall % 40 == 0)) {
            dbg("DIG target={} ticks={}/{} aligned={} dot={} xRot={} headYaw={} bodyYaw={} stall={}",
                    pick, digTicks, digRequired, al, f2(aimDot(c)), f1(mob.getXRot()), f1(mob.getYHeadRot()), f1(mob.yBodyRot), digStall);
        }
        if (digStall == 80) { cDigStall++; dumpNow("dig-stall-80t"); }
        if (!al) return;
        digStall = 0;
        digTicks++;
        if (mob instanceof AnimatedAttacker aa) aa.setAttackTicks(digTicks);
        if (digTicks % 6 == 0) mob.swing(InteractionHand.MAIN_HAND);
        double frac = (double) digTicks / digRequired;
        int stage = Mth.clamp((int) (frac * 10), 0, 9);
        if (stage != lastStage && level instanceof ServerLevel sl) { sl.destroyBlockProgress(mob.getId(), pick, stage); lastStage = stage; }
        if (frac >= 1) {
            level.destroyBlock(pick, true, mob);
            if (level instanceof ServerLevel sl) sl.destroyBlockProgress(mob.getId(), pick, -1);
            cBroken++;
            dbg("DIG broken={} total={}", pick, cBroken);
            cancelDig();
        }
    }

    private double aimDot(Vec3 c) {
        double dx = c.x-mob.getX(), dy = c.y-mob.getEyeY(), dz = c.z-mob.getZ();
        double len = Math.sqrt(dx*dx + dy*dy + dz*dz); if (len < 1e-4) return 1;
        dx /= len; dy /= len; dz /= len;
        float yr = (float) Math.toRadians(mob.getYHeadRot()), pr = (float) Math.toRadians(mob.getXRot());
        return (-Math.sin(yr)*Math.cos(pr))*dx + (-Math.sin(pr))*dy + (Math.cos(yr)*Math.cos(pr))*dz;
    }
    private boolean aligned(Vec3 c) { return aimDot(c) > 0.906; }
    private static float approach(float cur, float target, float max) {
        return cur + Mth.clamp(Mth.wrapDegrees(target - cur), -max, max);
    }
    private void cancelDig() {
        if (digTarget != null && level instanceof ServerLevel sl) sl.destroyBlockProgress(mob.getId(), digTarget, -1);
        digTarget = null; digTicks = 0; lastStage = -1;
        if (mob instanceof AnimatedAttacker aa) { aa.setBreakingBlock(null); aa.setAttackingState(false); aa.setAttackTicks(0); }
    }
}