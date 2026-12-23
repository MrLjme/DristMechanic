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
import java.util.Arrays;
import java.util.List;

/**
 * Единая навигация ботов: A* поиск, движение, прицеливание и ломание блоков в одном графе.
 * Стоимость ребра = реальное время (ходьба + ломание рукой по формуле игрока).
 * Без прыжков/паркура/установки блоков. Хитбоксы учитываются (footprint fw x fw, высота fh).
 *
 * Ключевые инварианты:
 *  1) goalPos всегда равен реальному последнему поисковому(goal) — единый источник правды.
 *  2) REUSE пути только если путь ведёт именно к запрошенной клетке (pathGoal).
 *  3) Собственное ломание НЕ вызывает полный репас: клетки плана отфильтрованы в shouldRecomputePath.
 *  4) Шаги валидируются лениво каждый тик; репас только когда текущий шаг реально сломан.
 *  5) Ломаем минимальный набор клеток (как Baritone); опорный блок назначения никогда не ломается.
 *  6) Ломание — только боевой/рабочий контекст (canBreak).
 *
 * Оптимизация (без изменения геймплея):
 *  - Индексная бинарная куча с decrease-key (корректный A*), растёт динамически.
 *  - Генерация ходов без аллокаций: пул Move, скретч-буферы клеток, упакованный standable,
 *    кэш опоры узла, переиспользуемые fastutil-карты.
 *  - shouldRecomputePath смотрит только ближайшие шаги -> нет O(N^2) репасов в рейде.
 *  - Трекинг цели: интервал зависит от дистанции + пропуск поиска, если цель у конца пути.
 *  - Кэш клеток на тик для исполнения; digTick кэширует цель и LOS.
 *  - Путь корректно достигает isDone() на последнем шаге.
 *
 * Производительность (v2, геймплей идентичен):
 *  - Троттлинг репаса покрывает и завершённые пути: ветка SmartMelee "isDone -> moveTo каждый тик"
 *    больше не запускает полный A* каждый тик (главный источник лага при 100+ ботах).
 *  - info(): сначала кэш, cum-override только для не-воздуха и непустого cum (меньше хешей).
 *  - lavaAdj и число водяных соседей мемоизированы в старших битах cellCache (cum-независимы).
 *  - standable мемоизирован для узлов с пустым cum (открытый рельеф).
 *  - Соседние ключи через unpack+asLong без BlockPos.of в горячих циклах.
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
            sb.append(" stepValid=").append((checkStep(s) & 1) != 0).append(" hasSolid=").append(hasSolidT(s));
            sb.append(" support=").append(f2(maxSupportT(s.x, s.y - 1, s.z)));
        }
        sb.append(" | digTarget=").append(digTarget).append(" digTicks=").append(digTicks).append("/").append(digRequired).append(" stage=").append(lastStage);
        if (mob instanceof AnimatedAttacker aa) sb.append(" aa.breaking=").append(aa.getBreakingBlock()).append(" aa.attacking=").append(aa.isAttackingState()).append(" aa.ticks=").append(aa.getAttackTicks());
        sb.append(" | stuck=").append(stuckTicks).append(" walkStall=").append(walkStall).append(" digStall=").append(digStall);
        long now = level.getGameTime();
        sb.append(" failUntil=").append(failUntil).append(" lastRepath=").append(lastRepath).append(" now=").append(now);
        sb.append(" | goalPos=").append(goalPos).append(" pathGoal=").append(pathGoal).append(" acc=").append(goalAccuracy)
                .append(" tracked=").append(tracked == null ? "null" : tracked.blockPosition());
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
    private static final double SQRT2 = 1.41421356;
    private static final int[][] DIRS = {{1,0},{1,1},{0,1},{-1,1},{-1,0},{-1,-1},{0,-1},{1,-1}};
    private static final int[][] NEIGH = {{1,0,0},{-1,0,0},{0,0,1},{0,0,-1},{0,1,0}};
    private static final int[] START_OFFSETS = {0, -1, 1, -2, -3};
    private static final long[] EMPTY_BREAKS = new long[0];
    private static final LongOpenHashSet EMPTY_CUM = new LongOpenHashSet(0);
    private static final int RECOMPUTE_LOOKAHEAD = 4;

    // Минимальный интервал между полными поисками (в тиках), в т.ч. для завершённых путей.
    private static final int MIN_REPATH_INTERVAL = 10;
    // Старшие биты значения cellCache (classify занимает биты 0..25):
    private static final int LAVA_ADJ_VALID = 1 << 26;   // лава-соседство посчитано
    private static final int LAVA_ADJ_YES   = 1 << 27;   // рядом есть лава
    private static final int WATER_ADJ_SHIFT = 28;       // bits 28..30: (число водяных соседей + 1), 0 = не посчитано
    private static final int WATER_ADJ_MASK  = 7;

    private final int fw, fh;
    private double breakSpeed = 1.0;

    private List<Step> steps = new ArrayList<>();
    private int stepIndex;
    private BlockPos goalPos, pathGoal;
    private int goalAccuracy;
    @Nullable private Entity tracked;
    private BlockPos trackedCell;
    private final LongOpenHashSet plannedCells = new LongOpenHashSet();

    private long lastRepath, failUntil, lastTrackCheck;
    private int stuckTicks, digTicks, digRequired, lastStage = -1;
    @Nullable private BlockPos digTarget;
    private Vec3 lastPos = Vec3.ZERO;
    private long digClipTick;
    private double digClipX, digClipY, digClipZ;

    private final Long2IntOpenHashMap tickCache = new Long2IntOpenHashMap(256);
    private long tickStamp = Long.MIN_VALUE;

    private final Long2ObjectOpenHashMap<SNode> nodeMap = new Long2ObjectOpenHashMap<>(1024);
    private final Long2IntOpenHashMap cellCache = new Long2IntOpenHashMap(4096);
    private final Long2IntOpenHashMap standCache = new Long2IntOpenHashMap(1024);
    private SNode[] heap = new SNode[0];
    private int heapSize;
    private Move[] movePool = new Move[0];
    private long[] cellScratch = new long[0];
    private long[] breakScratch = new long[0];

    public BotNavigation(Mob mob, Level level) {
        super(mob, level);
        this.fw = Math.max(1, Mth.ceil(mob.getBbWidth()));
        this.fh = Math.max(1, Mth.ceil(mob.getBbHeight()));
        dbg("INIT fw={} fh={} bb={}x{} pos={}", fw, fh, f2(mob.getBbWidth()), f2(mob.getBbHeight()), fmt(mob.position()));
    }

    public void setBreakSpeed(double v) { this.breakSpeed = Math.max(0.05, v); }

    private boolean canBreak() { return tracked != null || mob.isAggressive(); }

    // ======================= совместимость с PathNavigation =======================

    @Override protected Vec3 getTempMobPos() { return new Vec3(mob.getX(), mob.getY(), mob.getZ()); }
    @Override protected boolean canUpdatePath() { return !mob.isPassenger(); }
    @Override protected void trimPath() { }

    @Override public boolean isStableDestination(BlockPos pos) {
        return supportTopQ(tinfo(BlockPos.asLong(pos.getX(), pos.getY() - 1, pos.getZ()))) >= 0;
    }

    @Nullable @Override public Path createPath(Entity target, int accuracy) {
        BlockPos cell = target.blockPosition();
        if (path != null && !path.isDone() && cell.equals(trackedCell) && cell.equals(pathGoal) && currentStepValid()) {
            this.tracked = target;
            dbg("createPath(Entity) REUSE cell={}", cell);
            return path;
        }
        dbg("createPath(Entity) target={} cell={} acc={}", cell, cell, accuracy);
        this.tracked = target; this.trackedCell = cell;
        return pathTo(cell, accuracy);
    }

    @Override public boolean moveTo(Entity target, double speed) {
        Path p = createPath(target, 0);
        boolean ok = p != null && moveTo(p, speed);
        if (DEBUG) dbg("moveTo(Entity) target={} speed={} -> {}", target.blockPosition(), f2(speed), ok);
        return ok;
    }

    @Nullable @Override public Path createPath(BlockPos pos, int accuracy) {
        if (level.isClientSide) return null;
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
        // Троттлинг и для завершённых путей: иначе ветка "isDone -> moveTo" в goal запускает полный A* каждый тик.
        if (path != null && now - lastRepath < MIN_REPATH_INTERVAL) {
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
        if (path == null || path.isDone() || steps.isEmpty()) return false;
        long key = pos.asLong();
        if (plannedCells.contains(key)) return false;
        int end = Math.min(stepIndex + RECOMPUTE_LOOKAHEAD, steps.size());
        int px = pos.getX(), py = pos.getY(), pz = pos.getZ();
        for (int i = stepIndex; i < end; i++) {
            Step s = steps.get(i);
            if (px >= s.x && px < s.x + fw && pz >= s.z && pz < s.z + fw && py >= s.y - 1 && py <= s.y + fh) {
                cShouldRecompute++;
                return true;
            }
            for (long k : s.clear) if (k == key) { cShouldRecompute++; return true; }
        }
        return false;
    }

    @Override public void stop() {
        dbg("STOP (stepsDone={} broken={})", cSteps, cBroken);
        cancelDig();
        steps.clear(); stepIndex = 0;
        plannedCells.clear();
        tracked = null; trackedCell = null;
        goalPos = null; pathGoal = null; failUntil = 0; lastTrackCheck = 0;
        super.stop();
    }

    // ======================= поиск пути (A*) =======================

    private static final class SNode {
        final int x, y, z; final long key;
        double g, f, sup = 1.0;
        SNode parent; long[] breaks = EMPTY_BREAKS; LongOpenHashSet cum = EMPTY_CUM;
        boolean closed; int heapIdx = -1;
        SNode(int x, int y, int z) { this.x = x; this.y = y; this.z = z; this.key = BlockPos.asLong(x, y, z); }
    }
    private static final class Step {
        final int x, y, z; final long[] clear;
        Step(int x, int y, int z, long[] clear) { this.x = x; this.y = y; this.z = z; this.clear = clear; }
    }
    private static final class Move {
        int x, y, z; long key; double cost, sup; long[] breaks = EMPTY_BREAKS;
    }

    private void ensureBuffers(int maxExp, int maxDrop) {
        int movesNeed = 8 * (3 + maxDrop) + 1;
        if (movePool.length < movesNeed) {
            movePool = new Move[movesNeed];
            for (int i = 0; i < movesNeed; i++) movePool[i] = new Move();
        }
        int cellsNeed = fw * fw * (maxDrop + fh + 2) + 8;
        if (cellScratch.length < cellsNeed) { cellScratch = new long[cellsNeed]; breakScratch = new long[cellsNeed]; }
        // Начальная ёмкость; куча растёт динамически в heapPush (фронт > бюджета раскрытий).
        if (heap.length < maxExp + 2) heap = new SNode[maxExp + 2];
    }

    // --- индексная бинарная куча (decrease-key, динамический рост) ---
    private static boolean less(SNode a, SNode b) { return a.f < b.f || (a.f == b.f && a.g > b.g); }
    private void heapPush(SNode n) {
        if (heapSize == heap.length) heap = Arrays.copyOf(heap, Math.max(16, heap.length << 1));
        heap[heapSize] = n; n.heapIdx = heapSize; heapSize++;
        heapSiftUp(n.heapIdx);
    }
    private void heapSiftUp(int i) {
        SNode[] a = heap;
        while (i > 0) {
            int p = (i - 1) >> 1;
            if (less(a[i], a[p])) { SNode t = a[i]; a[i] = a[p]; a[p] = t; a[i].heapIdx = i; a[p].heapIdx = p; i = p; }
            else break;
        }
    }
    private void heapSiftDown(int i) {
        SNode[] a = heap; int n = heapSize;
        while (true) {
            int l = 2 * i + 1, r = l + 1, m = i;
            if (l < n && less(a[l], a[m])) m = l;
            if (r < n && less(a[r], a[m])) m = r;
            if (m == i) break;
            SNode t = a[i]; a[i] = a[m]; a[m] = t; a[i].heapIdx = i; a[m].heapIdx = m; i = m;
        }
    }
    private SNode heapPoll() {
        SNode root = heap[0];
        heapSize--;
        if (heapSize > 0) {
            SNode last = heap[heapSize];
            heap[0] = last; last.heapIdx = 0;
            heapSiftDown(0);
        }
        heap[heapSize] = null;
        root.heapIdx = -1;
        return root;
    }

    @Nullable private Path search(BlockPos goal, int accuracy) {
        long t0 = System.nanoTime();
        cSearch++;
        this.goalPos = goal; this.goalAccuracy = accuracy;
        int[] s = startCell();
        if (s == null) { cSearchFail++; dbg("SEARCH start=null pos={} onGround={} -> NULL", fmt(mob.position()), mob.onGround()); return null; }
        int gx = goal.getX(), gy = goal.getY(), gz = goal.getZ();
        if (Math.abs(s[0]-gx) + Math.abs(s[1]-gy) + Math.abs(s[2]-gz) <= accuracy) {
            dbg("SEARCH already-at-goal start={} goal={} acc={}", s, goal, accuracy); return null;
        }
        double walk = walkCost();
        int range = (int) mob.getAttributeBaseValue(Attributes.FOLLOW_RANGE);
        int maxExp = Mth.clamp(range * range * 4, 512, 8192);
        int rl = range + 8;
        int stepH = (int) Math.floor(mob.getAttributeValue(Attributes.STEP_HEIGHT));
        int maxDrop = Math.max(1, (int) Math.floor(mob.getAttributeValue(Attributes.SAFE_FALL_DISTANCE)));
        ensureBuffers(maxExp, maxDrop);
        nodeMap.clear(); cellCache.clear(); standCache.clear();
        for (int i = 0; i < heapSize; i++) heap[i] = null; // освобождаем узлы прошлого поиска
        heapSize = 0;

        SNode start = new SNode(s[0], s[1], s[2]);
        start.g = 0; start.cum = EMPTY_CUM;
        int st0 = standable(s[0], s[1], s[2], EMPTY_CUM, cellCache);
        start.sup = st0 >= 0 ? (st0 & 255) / 255.0 : 1.0;
        start.f = h(start.x, start.y, start.z, gx, gy, gz, walk);
        nodeMap.put(start.key, start); heapPush(start);
        SNode best = start; double bestH = start.f;
        int exp = 0;
        while (heapSize > 0 && exp < maxExp) {
            SNode cur = heapPoll();
            cur.closed = true; exp++;
            double hh = h(cur.x, cur.y, cur.z, gx, gy, gz, walk);
            if (hh < bestH) { bestH = hh; best = cur; }
            if (Math.abs(cur.x-gx) + Math.abs(cur.y-gy) + Math.abs(cur.z-gz) <= accuracy) {
                Path p = build(start, cur, goal, true);
                dbg("SEARCH REACHED exp={}/{} cost={}t nodes={} steps={} ms={}",
                        exp, maxExp, f1((float)cur.g), p.getNodeCount(), steps.size(), f2((System.nanoTime()-t0)/1e6));
                return p;
            }
            if (Math.abs(cur.x-s[0]) > rl || Math.abs(cur.z-s[2]) > rl || Math.abs(cur.y-s[1]) > rl) continue;
            int mc = moves(cur, cellCache, walk, maxDrop, stepH);
            for (int i = 0; i < mc; i++) {
                Move m = movePool[i];
                SNode n = nodeMap.get(m.key);
                if (n == null) { n = new SNode(m.x, m.y, m.z); nodeMap.put(m.key, n); }
                if (n.closed) continue;
                double ng = cur.g + m.cost;
                if (ng < n.g - 1e-9 || (n.parent == null && n != start)) {
                    n.g = ng; n.parent = cur; n.breaks = m.breaks; n.sup = m.sup;
                    if (m.breaks.length == 0) n.cum = cur.cum;
                    else { LongOpenHashSet cs = new LongOpenHashSet(cur.cum); for (long b : m.breaks) cs.add(b); n.cum = cs; }
                    n.f = ng + h(n.x, n.y, n.z, gx, gy, gz, walk);
                    if (n.heapIdx >= 0) heapSiftUp(n.heapIdx); else heapPush(n);
                }
            }
        }
        if (best != start) {
            Path p = build(start, best, goal, false);
            cSearchFail++;
            dbg("SEARCH PARTIAL exp={}/{} bestH={} cost={}t nodes={} ms={}",
                    exp, maxExp, f2(bestH), f1((float)best.g), p.getNodeCount(), f2((System.nanoTime()-t0)/1e6));
            return p;
        }
        cSearchFail++;
        dbg("SEARCH NULL exp={}/{} bestH={} ms={}", exp, maxExp, f2(bestH), f2((System.nanoTime()-t0)/1e6));
        return null;
    }

    private double h(int x, int y, int z, int gx, int gy, int gz, double walk) {
        int dx = Math.abs(x-gx), dz = Math.abs(z-gz), dy = Math.abs(y-gy);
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
        List<Node> pn = new ArrayList<>(chain.size());
        List<Step> st = new ArrayList<>(Math.max(0, chain.size() - 1));
        for (int i = chain.size() - 1; i >= 0; i--) {
            SNode n = chain.get(i);
            Node node = new Node(n.x, n.y, n.z); node.type = PathType.WALKABLE; pn.add(node);
            if (i < chain.size() - 1) st.add(new Step(n.x, n.y, n.z, clearCells(chain.get(i + 1), n)));
        }
        this.steps = st; this.stepIndex = 0; this.pathGoal = goal;
        plannedCells.clear();
        for (Step step : st) for (long k : step.clear) plannedCells.add(k);
        walkStall = 0; digStall = 0; lastLoggedStep = -1;
        Path p = new Path(pn, goal, reached);
        this.path = p;
        if (st.isEmpty()) p.advance();
        return p;
    }

    private long[] clearCells(SNode prev, SNode n) {
        int dx = Integer.signum(n.x-prev.x), dz = Integer.signum(n.z-prev.z), dy = n.y-prev.y;
        if (dy == 1) {
            boolean headroom = maxSupportT(n.x, n.y-1, n.z) < 0.999;
            long[] a = new long[fw*fw*fh + fw*fw + (headroom ? fw*fw : 0)];
            int k = 0;
            for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++) {
                for (int fy = 0; fy < fh; fy++) a[k++] = BlockPos.asLong(n.x+fx, n.y+fy, n.z+fz);
                a[k++] = BlockPos.asLong(prev.x+fx, prev.y+fh, prev.z+fz);
                if (headroom) a[k++] = BlockPos.asLong(n.x+fx, n.y+fh, n.z+fz);
            }
            if (fw > 1) k = dedup(a, k);
            return k == a.length ? a : Arrays.copyOf(a, k);
        } else if (dy < 0 && (dx != 0 || dz != 0)) {
            int layers = -dy + fh;
            long[] a = new long[fw*fw*layers]; int k = 0;
            for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++)
                for (int fy = 0; fy < layers; fy++) a[k++] = BlockPos.asLong(n.x+fx, n.y+fy, n.z+fz);
            return a;
        } else if (dy == 0 && (dx != 0 || dz != 0)) {
            int layers = fh + (maxSupportT(n.x, n.y-1, n.z) < 0.999 ? 1 : 0);
            long[] a = new long[fw*fw*layers]; int k = 0;
            for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++)
                for (int fy = 0; fy < layers; fy++) a[k++] = BlockPos.asLong(n.x+fx, n.y+fy, n.z+fz);
            return a;
        } else if (dy == -1 && dx == 0 && dz == 0) {
            long[] a = new long[fw*fw*fh]; int k = 0;
            for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++)
                for (int fy = 0; fy < fh; fy++) a[k++] = BlockPos.asLong(n.x+fx, n.y+fy, n.z+fz);
            return a;
        }
        return EMPTY_BREAKS;
    }

    // ======================= генерация ходов (без аллокаций) =======================

    private int addMove(int cnt, int x, int y, int z, double cost, long[] breaks, double sup) {
        Move m = movePool[cnt];
        m.x = x; m.y = y; m.z = z; m.key = BlockPos.asLong(x, y, z);
        m.cost = cost; m.breaks = breaks; m.sup = sup;
        return cnt + 1;
    }

    private int moves(SNode cur, Long2IntOpenHashMap cache, double walk, int maxDrop, int stepH) {
        int cnt = 0;
        boolean breakOk = canBreak();
        int x = cur.x, y = cur.y, z = cur.z;
        LongOpenHashSet cum = cur.cum;
        double ex = x + fw/2.0, ey = y - 1 + cur.sup + mob.getEyeHeight(), ez = z + fw/2.0;
        for (int[] d : DIRS) {
            int nx = x + d[0], nz = z + d[1]; boolean diag = d[0] != 0 && d[1] != 0;
            double base = walk * (diag ? SQRT2 : 1.0);
            if (diag && (!bodyClear(x+d[0], y, z, cum, cache) || !bodyClear(x, y, z+d[1], cum, cache))) continue;
            int sw = standable(nx, y, nz, cum, cache);
            if (sw >= 0) cnt = addMove(cnt, nx, y, nz, base + ((sw & 256) != 0 ? 15 : 0), EMPTY_BREAKS, (sw & 255) / 255.0);
            if (stepH >= 1) {
                boolean okd = !diag || (standable(x+d[0], y, z, cum, cache) >= 0 && standable(x, y, z+d[1], cum, cache) >= 0);
                if (okd) {
                    int su = standable(nx, y+1, nz, cum, cache);
                    if (su >= 0 && bodyClear(x, y+fh, z, cum, cache))
                        cnt = addMove(cnt, nx, y+1, nz, base + 3 + ((su & 256) != 0 ? 15 : 0), EMPTY_BREAKS, (su & 255) / 255.0);
                    else if (breakOk && supAny(nx, y, nz, cum, cache)) {
                        int an = ascendCells(x, y, z, nx, nz, cache);
                        long[] br = collectBreaks(cellScratch, an, ex, ey, ez, cum, cache);
                        if (br != null && br.length > 0)
                            cnt = addMove(cnt, nx, y+1, nz, base + 3 + breakCost(br, cum, cache), br, maxSupport(nx, y, nz, cum, cache));
                    }
                }
            }
            for (int dd = 1; dd <= maxDrop; dd++) {
                int ny = y - dd;
                int sd = standable(nx, ny, nz, cum, cache);
                int sn = shaftCells(nx, ny, nz, dd);
                if (sd >= 0 && allClear(cellScratch, sn, cum, cache))
                    cnt = addMove(cnt, nx, ny, nz, base + 4 + 2*dd + ((sd & 256) != 0 ? 15 : 0), EMPTY_BREAKS, (sd & 255) / 255.0);
                else if (breakOk && supAny(nx, ny-1, nz, cum, cache)) {
                    long[] br = collectBreaks(cellScratch, sn, ex, ey, ez, cum, cache);
                    if (br != null && br.length > 0)
                        cnt = addMove(cnt, nx, ny, nz, base + 4 + 2*dd + breakCost(br, cum, cache), br, maxSupport(nx, ny-1, nz, cum, cache));
                }
            }
            if (breakOk && sw < 0 && supAny(nx, y-1, nz, cum, cache)) {
                boolean headroom = maxSupport(nx, y-1, nz, cum, cache) < 0.999;
                int tn = tunnelCells(nx, y, nz, headroom);
                long[] br = collectBreaks(cellScratch, tn, ex, ey, ez, cum, cache);
                if (br != null && br.length > 0)
                    cnt = addMove(cnt, nx, y, nz, base + breakCost(br, cum, cache), br, maxSupport(nx, y-1, nz, cum, cache));
            }
        }
        if (!breakOk) return cnt;
        int bn = belowCells(x, y, z);
        int m = 0; boolean ok = true;
        for (int i = 0; i < bn; i++) {
            long b = cellScratch[i];
            int t = type(info(b, cum, cache));
            if (t == GROUND || t == SOLID) {
                if (!breakable(b, cum, cache) || lavaAdj(b, cache)) { ok = false; break; }
                breakScratch[m++] = b;
            }
        }
        if (ok && m > 0 && supAny(x, y-2, z, cum, cache) && !dangerBelow(x, y-2, z, cum, cache)) {
            long[] br = collectBreaks(breakScratch, m, ex, ey, ez, cum, cache);
            if (br != null && br.length > 0)
                cnt = addMove(cnt, x, y-1, z, 6 + breakCost(br, cum, cache), br, maxSupport(x, y-2, z, cum, cache));
        }
        return cnt;
    }

    private int ascendCells(int x, int y, int z, int nx, int nz, Long2IntOpenHashMap c) {
        boolean headroom = maxSupport(nx, y, nz, null, c) < 0.999;
        int n = 0;
        for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++) {
            for (int fy = 0; fy < fh; fy++) cellScratch[n++] = BlockPos.asLong(nx+fx, y+1+fy, nz+fz);
            cellScratch[n++] = BlockPos.asLong(x+fx, y+fh, z+fz);
            if (headroom) cellScratch[n++] = BlockPos.asLong(nx+fx, y+1+fh, nz+fz);
        }
        return fw > 1 ? dedup(cellScratch, n) : n;
    }
    private int shaftCells(int nx, int ny, int nz, int d) {
        int n = 0;
        for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++)
            for (int fy = 0; fy < d+fh; fy++) cellScratch[n++] = BlockPos.asLong(nx+fx, ny+fy, nz+fz);
        return n;
    }
    private int tunnelCells(int nx, int y, int nz, boolean headroom) {
        int layers = fh + (headroom ? 1 : 0), n = 0;
        for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++)
            for (int fy = 0; fy < layers; fy++) cellScratch[n++] = BlockPos.asLong(nx+fx, y+fy, nz+fz);
        return n;
    }
    private int belowCells(int x, int y, int z) {
        int n = 0;
        for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++) cellScratch[n++] = BlockPos.asLong(x+fx, y-1, z+fz);
        return n;
    }
    private static int dedup(long[] a, int n) {
        int out = 0;
        for (int i = 0; i < n; i++) {
            long v = a[i]; boolean dup = false;
            for (int j = 0; j < out; j++) if (a[j] == v) { dup = true; break; }
            if (!dup) a[out++] = v;
        }
        return out;
    }

    // ======================= работа с клетками =======================

    // Распаковка ключа BlockPos (битовая раскладка vanilla 1.18+: x@38(26), z@12(26), y@0(12)).
    private static int unpackX(long k) { return (int)(k >> 38); }
    private static int unpackY(long k) { return (int)(k << 52 >> 52); }
    private static int unpackZ(long k) { return (int)(k << 26 >> 38); }

    private int info(long key, @Nullable LongOpenHashSet cum, @Nullable Long2IntOpenHashMap c) {
        if (c == null) {
            if (cum != null && !cum.isEmpty() && cum.contains(key)) return AIR;
            return classify(key);
        }
        int v = c.getOrDefault(key, Integer.MIN_VALUE);
        if (v == Integer.MIN_VALUE) { v = classify(key); c.put(key, v); }
        // cum превращает только твёрдые клетки в воздух; для воздуха/воды проверка не нужна.
        int t = v & 7;
        if (t != AIR && t != WATER && cum != null && !cum.isEmpty() && cum.contains(key)) return AIR;
        return v;
    }
    private int info(int x, int y, int z, LongOpenHashSet cum, Long2IntOpenHashMap c) { return info(BlockPos.asLong(x, y, z), cum, c); }

    private int tinfo(long key) {
        long now = level.getGameTime();
        if (tickStamp != now) { tickCache.clear(); tickStamp = now; }
        int v = tickCache.getOrDefault(key, Integer.MIN_VALUE);
        if (v == Integer.MIN_VALUE) { v = classify(key); tickCache.put(key, v); }
        return v;
    }

    private int classify(long key) {
        BlockPos p = BlockPos.of(key);
        if (!level.isLoaded(p)) return SOLID | (UNBREAKABLE << 3);
        BlockState st = level.getBlockState(p);
        if (st.isAir()) return AIR;
        if (st.getFluidState().is(FluidTags.LAVA)) return LAVA;
        if (st.is(BlockTags.FIRE) || st.is(Blocks.CACTUS) || st.is(Blocks.WITHER_ROSE)
                || st.is(Blocks.LAVA_CAULDRON) || st.is(Blocks.CAMPFIRE) || st.is(Blocks.SOUL_CAMPFIRE)) return DANGER;
        int bt = breakTicks(st, p);
        int falling = (st.getBlock() instanceof FallingBlock) ? (1 << 25) : 0;
        if (st.is(Blocks.MAGMA_BLOCK)) return MAGMA | (bt << 3) | (255 << 16) | (1 << 24) | falling;
        var shape = st.getCollisionShape(level, p);
        if (shape.isEmpty()) return st.getFluidState().is(FluidTags.WATER) ? WATER : AIR;
        double top = shape.max(Direction.Axis.Y), min = shape.min(Direction.Axis.Y);
        int type = (min <= 1e-4 && top <= 1.0001) ? GROUND : SOLID;
        int t8 = Mth.clamp((int) Math.round(Math.min(top, 1.0) * 255), 0, 255);
        int full = (top >= 0.999 && top <= 1.001) ? 1 : 0;
        return type | (bt << 3) | (t8 << 16) | (full << 24) | falling;
    }
    private int breakTicks(BlockState st, BlockPos p) {
        float hard = st.getDestroySpeed(level, p);
        if (hard < 0) return UNBREAKABLE;
        if (hard == 0) return 1;
        int div = st.requiresCorrectToolForDrops() ? 100 : 30;
        return Mth.clamp((int) Math.ceil(hard * div / breakSpeed), 1, UNBREAKABLE - 1);
    }
    private static int type(int i) { return i & 7; }
    private static int bt(int i) { return (i >>> 3) & 8191; }
    private static boolean full(int i) { return ((i >>> 24) & 1) != 0; }
    private static boolean falling(int i) { return ((i >>> 25) & 1) != 0; }
    private static boolean clear(int i) { int t = type(i); return t == AIR || t == WATER; }
    private static int supportTopQ(int i) {
        int t = type(i);
        if (t == GROUND) return (i >>> 16) & 255;
        if (t == SOLID && full(i)) return 255;
        return -1;
    }
    private boolean breakable(long k, LongOpenHashSet cum, Long2IntOpenHashMap c) {
        int i = info(k, cum, c); int t = type(i); return (t == GROUND || t == SOLID) && bt(i) < UNBREAKABLE;
    }

    private boolean bodyClear(int x, int y, int z, LongOpenHashSet cum, Long2IntOpenHashMap c) {
        for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++) for (int fy = 0; fy < fh; fy++)
            if (!clear(info(x+fx, y+fy, z+fz, cum, c))) return false;
        return true;
    }
    private boolean allClear(long[] cells, int n, LongOpenHashSet cum, Long2IntOpenHashMap c) {
        for (int i = 0; i < n; i++) if (!clear(info(cells[i], cum, c))) return false; return true;
    }
    private boolean supAny(int x, int y, int z, LongOpenHashSet cum, Long2IntOpenHashMap c) {
        for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++)
            if (supportTopQ(info(x+fx, y, z+fz, cum, c)) >= 0) return true;
        return false;
    }
    private double maxSupport(int x, int y, int z, @Nullable LongOpenHashSet cum, Long2IntOpenHashMap c) {
        int q = -1;
        for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++) {
            int s = supportTopQ(info(x+fx, y, z+fz, cum, c));
            if (s > q) q = s;
        }
        return q < 0 ? -1 : q / 255.0;
    }
    private boolean dangerBelow(int x, int y, int z, LongOpenHashSet cum, Long2IntOpenHashMap c) {
        for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++) {
            int t = type(info(x+fx, y, z+fz, cum, c)); if (t == LAVA || t == DANGER || t == MAGMA) return true;
        }
        return false;
    }
    // Лава никогда не попадает в cum (collectBreaks её отбраковывает) => результат cum-независим и кэшируется.
    private boolean lavaAdj(long k, Long2IntOpenHashMap c) {
        if (c != null) {
            int v = info(k, null, c);
            if ((v & LAVA_ADJ_VALID) != 0) return (v & LAVA_ADJ_YES) != 0;
            boolean adj = lavaAdjRaw(k, c);
            c.put(k, v | LAVA_ADJ_VALID | (adj ? LAVA_ADJ_YES : 0));
            return adj;
        }
        return lavaAdjRaw(k, null);
    }
    private boolean lavaAdjRaw(long k, Long2IntOpenHashMap c) {
        int x = unpackX(k), y = unpackY(k), z = unpackZ(k);
        for (int[] o : NEIGH) if (type(info(x+o[0], y+o[1], z+o[2], null, c)) == LAVA) return true;
        return false;
    }
    // Число водяных соседей likewise cum-независимо (вода не попадает в cum).
    private int waterAdjCount(long k, Long2IntOpenHashMap c) {
        int v = info(k, null, c);
        int enc = (v >>> WATER_ADJ_SHIFT) & WATER_ADJ_MASK;
        if (enc != 0) return enc - 1;
        int x = unpackX(k), y = unpackY(k), z = unpackZ(k), n = 0;
        for (int[] o : NEIGH) if (type(info(x+o[0], y+o[1], z+o[2], null, c)) == WATER) n++;
        if (c != null) c.put(k, v | ((n + 1) << WATER_ADJ_SHIFT));
        return n;
    }

    private int standable(int x, int y, int z, LongOpenHashSet cum, Long2IntOpenHashMap c) {
        // При пустом cum результат зависит только от мира (стабилен внутри поиска) -> мемоизируем.
        if (c != null && (cum == null || cum.isEmpty())) {
            long k = BlockPos.asLong(x, y, z);
            int cv = standCache.getOrDefault(k, Integer.MIN_VALUE);
            if (cv != Integer.MIN_VALUE) return cv;
            int r = standableRaw(x, y, z, cum, c);
            standCache.put(k, r);
            return r;
        }
        return standableRaw(x, y, z, cum, c);
    }
    private int standableRaw(int x, int y, int z, LongOpenHashSet cum, Long2IntOpenHashMap c) {
        int gtop = -1; boolean water = false, any = false;
        for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++) {
            int q = supportTopQ(info(x+fx, y-1, z+fz, cum, c));
            if (q >= 0) { any = true; if (q > gtop) gtop = q; }
            for (int fy = 0; fy < fh; fy++) {
                int i = info(x+fx, y+fy, z+fz, cum, c);
                if (!clear(i)) return -1;
                if (fy == 0 && type(i) == WATER) water = true;
            }
        }
        if (!any) return -1;
        if (gtop < 255) for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++)
            if (!clear(info(x+fx, y+fh, z+fz, cum, c))) return -1;
        return gtop | (water ? 256 : 0);
    }

    @Nullable private long[] collectBreaks(long[] cells, int n, double ex, double ey, double ez,
                                           LongOpenHashSet cum, Long2IntOpenHashMap c) {
        int out = 0;
        for (int i = 0; i < n; i++) {
            long k = cells[i];
            int inf = info(k, cum, c); int t = type(inf);
            if (t == AIR || t == WATER) continue;
            if (t == DANGER || t == LAVA || t == MAGMA || bt(inf) >= UNBREAKABLE) return null;
            if (lavaAdj(k, c)) return null;
            int px = unpackX(k), py = unpackY(k), pz = unpackZ(k);
            double dx = px+0.5-ex, dy = py+0.5-ey, dz = pz+0.5-ez;
            if (dx*dx + dy*dy + dz*dz > REACH*REACH) return null;
            cells[out++] = k;
        }
        if (out == 0) return EMPTY_BREAKS;
        for (int i = 0; i < out; i++) if (!rayClear(ex, ey, ez, BlockPos.of(cells[i]), cells, out, cum, c)) return null;
        return Arrays.copyOf(cells, out);
    }
    private double breakCost(long[] br, LongOpenHashSet cum, Long2IntOpenHashMap c) {
        double cost = 0;
        for (long k : br) {
            cost += bt(info(k, cum, c)) + 5;
            cost += 20.0 * waterAdjCount(k, c);
            int x = unpackX(k), y = unpackY(k), z = unpackZ(k);
            int above = info(x, y+1, z, cum, c);
            if (bt(above) < UNBREAKABLE && falling(above)) cost += bt(above);
        }
        return cost;
    }

    private boolean rayClear(double ex, double ey, double ez, BlockPos target, long[] set, int n,
                             LongOpenHashSet cum, Long2IntOpenHashMap c) {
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
            boolean inSet = false;
            for (int j = 0; j < n; j++) if (set[j] == k) { inSet = true; break; }
            if (!inSet && !clear(info(k, cum, c))) return false;
            if (tmx < tmy && tmx < tmz) { x += sx; tmx += tdx; }
            else if (tmy < tmz) { y += sy; tmy += tdy; }
            else { z += sz; tmz += tdz; }
        }
        return true;
    }

    private int[] startCell() {
        int ax = Mth.floor(mob.getX() - fw/2.0 + 0.5), az = Mth.floor(mob.getZ() - fw/2.0 + 0.5);
        int ay = Mth.floor(mob.getY() + 0.5);
        for (int o : START_OFFSETS) {
            if (standable(ax, ay+o, az, null, null) >= 0) return new int[]{ax, ay+o, az};
        }
        boolean g = mob.onGround();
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
            double dSq = mob.distanceToSqr(tracked);
            int interval = dSq <= 64 ? 5 : dSq <= 400 ? 10 : 20;
            if (now - lastTrackCheck >= interval) {
                lastTrackCheck = now;
                if (now >= failUntil && now - lastRepath >= 10) {
                    BlockPos tc = tracked.blockPosition();
                    if (!tc.equals(trackedCell)) {
                        trackedCell = tc;
                        int d = pathGoal == null ? Integer.MAX_VALUE
                                : Math.abs(tc.getX()-pathGoal.getX()) + Math.abs(tc.getY()-pathGoal.getY()) + Math.abs(tc.getZ()-pathGoal.getZ());
                        if (d > 2) {
                            dbg("tracked moved {} -> repath", tc);
                            Path p = search(tc, 0); lastRepath = now;
                            if (p == null) failUntil = now + 40;
                        }
                    }
                }
            }
        }
        if (stepIndex >= steps.size()) return;
        Step s = steps.get(stepIndex);
        if (DEBUG && stepIndex != lastLoggedStep) {
            lastLoggedStep = stepIndex;
            dbg("STEP {} dest={},{},{} clearCells={} hasSolid={} support={}", stepIndex, s.x, s.y, s.z, s.clear.length, hasSolidT(s), f2(maxSupportT(s.x, s.y-1, s.z)));
        }
        int flags = checkStep(s);
        if ((flags & 1) == 0) {
            dbg("REPATH reason=stepInvalid step={}", stepIndex);
            dumpNow("stepInvalid");
            mob.getMoveControl().setWantedPosition(mob.getX(), mob.getY(), mob.getZ(), 0.0);
            repath(now);
            return;
        }
        if ((flags & 2) != 0) {
            if (!canBreak()) {
                mob.getMoveControl().setWantedPosition(mob.getX(), mob.getY(), mob.getZ(), 0.0);
                repath(now);
                return;
            }
            digTick(s); stuckTicks = 0; walkStall = 0;
        } else {
            walkTick(s); detectStuck(); digStall = 0;
            if (digTarget == null) {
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

    private int checkStep(Step s) {
        if (!supAnyT(s.x, s.y-1, s.z)) return 0;
        int flags = 1;
        for (long k : s.clear) {
            int i = tinfo(k); int t = type(i);
            if (t == LAVA || t == DANGER || t == MAGMA) return 0;
            if (t == GROUND || t == SOLID) {
                if (bt(i) >= UNBREAKABLE) return 0;
                flags |= 2;
            }
        }
        return flags;
    }
    private boolean hasSolidT(Step s) {
        for (long k : s.clear) { int t = type(tinfo(k)); if (t == GROUND || t == SOLID) return true; }
        return false;
    }
    private boolean currentStepValid() { return stepIndex < steps.size() && (checkStep(steps.get(stepIndex)) & 1) != 0; }

    private boolean supAnyT(int x, int y, int z) {
        for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++)
            if (supportTopQ(tinfo(BlockPos.asLong(x+fx, y, z+fz))) >= 0) return true;
        return false;
    }
    private double maxSupportT(int x, int y, int z) {
        int q = -1;
        for (int fx = 0; fx < fw; fx++) for (int fz = 0; fz < fw; fz++) {
            int s = supportTopQ(tinfo(BlockPos.asLong(x+fx, y, z+fz)));
            if (s > q) q = s;
        }
        return q < 0 ? -1 : q / 255.0;
    }
    private boolean lavaAdjT(long k) {
        BlockPos p = BlockPos.of(k);
        for (int[] o : NEIGH) if (type(tinfo(BlockPos.asLong(p.getX()+o[0], p.getY()+o[1], p.getZ()+o[2]))) == LAVA) return true;
        return false;
    }

    private void walkTick(Step s) {
        cancelDig();
        double cx = s.x + fw/2.0, cz = s.z + fw/2.0;
        double gy = s.y - 1 + Math.max(0.5, maxSupportT(s.x, s.y-1, s.z));
        mob.getMoveControl().setWantedPosition(cx, gy, cz, speedModifier);
        double r = fw == 1 ? 0.3 : 0.2;
        double dx = mob.getX()-cx, dz = mob.getZ()-cz;
        boolean arrived = dx*dx + dz*dz < r*r && Math.abs(mob.getY()-gy) < 0.6;
        walkStall++;
        if (DEBUG && (walkStall % 20 == 1 || arrived)) {
            dbg("WALK step={} want={} gy={} pos={} dXZ={} dY={} r={} onGround={} arrived={} stall={}",
                    stepIndex, f2(cx)+","+f2(cz), f2(gy), fmt(mob.position()), f2(Math.hypot(dx,dz)), f2(Math.abs(mob.getY()-gy)), r, mob.onGround(), arrived, walkStall);
        }
        if (arrived) {
            path.advance(); stepIndex++; cSteps++; stuckTicks = 0; walkStall = 0;
            if (stepIndex >= steps.size()) path.advance();
        }
        else if (walkStall == 60) { cWalkStall++; dumpNow("walk-stall-60t"); }
    }

    private void detectStuck() {
        Vec3 p = mob.position();
        if (p.distanceToSqr(lastPos) < 0.0004) stuckTicks++; else stuckTicks = 0;
        lastPos = p;
        if (mob instanceof AnimatedAttacker aa) { aa.setStuckTicks(stuckTicks); aa.setLastPos(p); }
        if (stuckTicks > 40) { stuckTicks = 0; cStuckReset++; dbg("STUCK reset -> repath"); dumpNow("stuck-40t"); repath(level.getGameTime()); }
    }

    private boolean cellInStep(Step s, long key) {
        for (long k : s.clear) if (k == key) return true;
        return false;
    }

    private void digTick(Step s) {
        if (mob instanceof AnimatedAttacker aa && digTarget != null && !digTarget.equals(aa.getBreakingBlock())) { digTarget = null; digTicks = 0; lastStage = -1; }
        double ex = mob.getX(), ey = mob.getEyeY(), ez = mob.getZ();
        long now = level.getGameTime();
        BlockPos pick = digTarget;
        if (pick != null) {
            long pk = pick.asLong();
            if (!cellInStep(s, pk)) pick = null;
            else {
                int i = tinfo(pk); int t = type(i);
                if (bt(i) >= UNBREAKABLE || lavaAdjT(pk)) { dbg("DIG cell unbreakable/lava {} -> repath", pick); repath(now); return; }
                if (t != GROUND && t != SOLID) pick = null;
                else {
                    double dx = pick.getX()+0.5-ex, dy = pick.getY()+0.5-ey, dz = pick.getZ()+0.5-ez;
                    if (dx*dx + dy*dy + dz*dz > REACH*REACH) pick = null;
                    else {
                        double mx = ex-digClipX, my = ey-digClipY, mz = ez-digClipZ;
                        if (now - digClipTick >= 5 || mx*mx + my*my + mz*mz > 1e-4) {
                            digClipTick = now; digClipX = ex; digClipY = ey; digClipZ = ez;
                            BlockHitResult hit = level.clip(new ClipContext(new Vec3(ex, ey, ez), Vec3.atCenterOf(pick), ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, mob));
                            if (!(hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(pick))) pick = null;
                        }
                    }
                }
            }
        }
        if (pick == null) {
            double bestD = Double.MAX_VALUE;
            for (long k : s.clear) {
                int i = tinfo(k); int t = type(i);
                if (t != GROUND && t != SOLID) continue;
                if (bt(i) >= UNBREAKABLE || lavaAdjT(k)) { dbg("DIG cell unbreakable/lava {} -> repath", BlockPos.of(k)); repath(now); return; }
                BlockPos p = BlockPos.of(k);
                double dx = p.getX()+0.5-ex, dy = p.getY()+0.5-ey, dz = p.getZ()+0.5-ez;
                double d = dx*dx + dy*dy + dz*dz;
                if (d > REACH*REACH || d >= bestD) continue;
                BlockHitResult hit = level.clip(new ClipContext(new Vec3(ex, ey, ez), Vec3.atCenterOf(p), ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, mob));
                if (hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(p)) { bestD = d; pick = p; }
            }
            if (pick == null) { digStall++; if (digStall == 1 || digStall % 40 == 0) { dbg("DIG no-pick (reach/LOS) step={} stall={}", stepIndex, digStall); dumpNow("dig-no-pick"); } repath(now); return; }
            digClipTick = now; digClipX = ex; digClipY = ey; digClipZ = ez;
        }
        if (!pick.equals(digTarget)) {
            cancelDig(); digTarget = pick; digTicks = 0; lastStage = -1; digStall = 0;
            digRequired = Math.max(1, bt(tinfo(pick.asLong())));
            if (mob instanceof AnimatedAttacker aa && mob instanceof PathfinderMob pm) aa.startBreakingBlock(pm, pick);
            dbg("DIG start target={} required={}t", pick, digRequired);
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
        digTarget = null; digTicks = 0; lastStage = -1; digClipTick = 0;
        if (mob instanceof AnimatedAttacker aa) { aa.setBreakingBlock(null); aa.setAttackingState(false); aa.setAttackTicks(0); }
    }
}