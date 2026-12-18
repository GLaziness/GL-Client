package mindustry.client.fallen.mapgen;

import arc.math.*;
import arc.math.geom.*;
import arc.struct.*;
import mindustry.content.*;
import mindustry.game.*;
import mindustry.world.*;

import java.util.*;

import static mindustry.client.fallen.mapgen.GenMap.*;

/**
 * Tower defense: город (восьмиугольник со стеной и рвом) из dark-panel дорог, ядро в центре, спавны у краёв карты.
 * Раскладка castle - порт _gen_td_one_map.py (озеро/замок фиксированного размера, город масштабируется от размера карты).
 */
public class TdGen{
    public enum Layout{
        /** полярный лабиринт, озеро и замок на острове */
        castle,
        /** прямоугольный лабиринт кварталов */
        grid,
        /** спиральные рукава от каждых ворот к центру */
        spiral,
        /** у каждых ворот свой сектор, дорога змейкой идёт к центру */
        serpentine
    }

    static final float ROAD_R = 1.8f, LAKE_IN = 62f, LAKE_OUT = 82f, CASTLE_WALL = 82f;
    static final int[] CORE_RINGS = {3, 23, 33, 43};

    public Layout layout = Layout.castle;
    public int size = 700, seed = 2, biome = 3;
    /** радиус вписанной окружности города как доля размера карты (уменьшается, если многоугольник не влезает) */
    public float city = 300f / 700f;
    /** сторон у города: 0..2 - города нет (раскладка на всю карту), 3..19 - многоугольник, 20+ - круг */
    public int sides = 8;
    /** шаг между дорогами (кольцами, клетками, витками) */
    public int step = 14;
    /** castle: число ячеек внутреннего кольца лабиринта */
    public int s0 = 11;
    /** castle: когда дуга ячейки >= 2 * minArc, кольцо делится вдвое мельче */
    public int minArc = 15;
    public int gates = 4, bridges = 3, cores = 16, canals = 3, trim = 1;
    /** spiral: перемычки между соседними витками */
    public int shortcuts = 4;
    /** castle/grid: доля дополнительных проходов (петель) */
    public float loops = 0.01f;
    /** извилистость дорог от ворот к спавнам */
    public float wind = 100f;
    /** castle/grid: true - длинные коридоры, false - много развилок */
    public boolean dfs = true;
    /** стенки толщиной 1 тайл вдоль всех дорог (стеной города из биома) */
    public boolean roadWalls = false;
    /** включённые пресеты руд (бит i = OrePreset.all().get(i), 0 - без руды) и множитель количества руды */
    public int orePresets = 1;
    public float ores = 1f;

    int W, H;
    float CX, CY, Rw;
    boolean[] road;
    float[] RAD, ANG, SHAPE;
    float[] sideCos, sideSin;
    Rand rng;
    GenMap g;

    public GenMap generate(){
        W = H = size;
        CX = (W - 1) / 2f;
        CY = (H - 1) / 2f;
        rng = new Rand(seed);
        Rand nr = new Rand(seed * 7919L + 13);
        Biome b = Biome.get(biome);
        Rw = size * city;
        int n = W * H;
        boolean walled = sides >= 3;
        sideCos = sideSin = null;
        if(!walled){
            //города нет: квадрат почти во всю карту, у краёв остаётся место под спавны
            Rw = CX - 36;
        }else if(sides < 20){
            sideCos = new float[sides];
            sideSin = new float[sides];
            float c = Mathf.cos(Mathf.PI / sides);
            for(int k = 0; k < sides; k++){
                sideCos[k] = Mathf.cos(k * TAU / sides);
                sideSin[k] = Mathf.sin(k * TAU / sides);
                //вершина вместе со рвом должна влезть в карту
                float va = (k + 0.5f) * TAU / sides;
                float bd = CX / Math.max(Math.abs(Mathf.cos(va)), Math.abs(Mathf.sin(va)));
                Rw = Math.min(Rw, (bd - 20) * c - 16);
            }
        }else{
            Rw = Math.min(Rw, CX - 36);
        }

        g = new GenMap(W, H);
        short[] floor = g.floor, block = g.block;
        road = new boolean[n];

        RAD = new float[n];
        ANG = new float[n];
        SHAPE = new float[n];
        for(int y = 0; y < H; y++){
            for(int x = 0; x < W; x++){
                int i = x + y * W;
                float dx = x - CX, dy = y - CY;
                RAD[i] = Mathf.len(dx, dy);
                ANG[i] = mod(Mathf.atan2(dx, dy), TAU);
                SHAPE[i] = shape(dx, dy);
            }
        }

        // 1. ландшафт
        float[] n1 = noise(nr, W, H, 90, 4), n2 = noise(nr, W, H, 40, 3), n3 = noise(nr, W, H, 25, 2);
        float[] q = quantiles(n1, null, bands(b.floors.size));
        float[] pq = quantiles(n1, null, 0.05f, 0.025f);
        float w80 = quantile(n2, 0.8f);
        for(int i = 0; i < n; i++){
            boolean pond = n1[i] < pq[0];
            Block f = b.floors.get(digitize(n1[i], q));
            if(pond) f = b.shallow;
            if(n1[i] < pq[1]) f = b.deep;
            floor[i] = f.id;
            if(n2[i] > w80 && !pond && b.walls.any()){
                block[i] = b.walls.get(Math.min(b.walls.size - 1, (int)(n3[i] * b.walls.size))).id;
            }
        }

        // 2. город, ров, стена
        if(walled){
            float[] nc = noise(nr, W, H, 30, 2);
            boolean[] cityMask = new boolean[n];
            for(int i = 0; i < n; i++) cityMask[i] = SHAPE[i] < Rw;
            float[] cq = quantiles(nc, cityMask, bands(b.cityFloors.size));
            short metal3 = b("metal-floor-3").id;
            for(int i = 0; i < n; i++){
                float o = SHAPE[i];
                if(o >= Rw + 16) continue;
                block[i] = 0;
                if(o < Rw) floor[i] = b.cityFloors.get(digitize(nc[i], cq)).id;
                else if(o < Rw + 4){
                    floor[i] = metal3;
                    block[i] = b.cityWall.id;
                }else if(o < Rw + 12) floor[i] = b.deep.id;
                else floor[i] = b.shallow.id;
            }
        }

        // 3. дороги внутри города: {радиус, угол} точек, откуда дорога ворот уходит наружу
        float rot = rng.nextFloat() * TAU;
        FloatSeq gateOut = new FloatSeq();
        switch(layout){
            case castle -> castle(b, nr, rot, gateOut);
            case grid -> grid(gateOut);
            case spiral -> spiral(gateOut);
            case serpentine -> serpentine(gateOut);
        }

        // площадь и ядро в центре
        for(int x = -9; x <= 9; x++){
            for(int y = -9; y <= 9; y++){
                if(x * x + y * y <= 72) road[((int)CX + x) + ((int)CY + y) * W] = true;
            }
        }
        g.cores.insert(0, new CoreSpot(Blocks.coreNucleus, Team.sharded, (int)CX, (int)CY));

        // 4. ворота и дороги к спавнам
        for(int k = 0; k < gateOut.size; k += 2){
            float r0 = gateOut.get(k), a = gateOut.get(k + 1), r = r0;
            float ex = Mathf.cos(a), ey = Mathf.sin(a);
            //спавн у края карты по направлению ворот
            float t = Math.min(ex != 0 ? (CX - 14) / Math.abs(ex) : Float.MAX_VALUE, ey != 0 ? (CY - 14) / Math.abs(ey) : Float.MAX_VALUE);
            Vec2 p;
            //прямо через стену и ров, но не дальше спавна
            while(true){
                p = polar(r, a);
                int px = (int)p.x, py = (int)p.y;
                if(!g.in(px, py) || SHAPE[px + py * W] >= Rw + 22 || r >= t - 8) break;
                r += 1;
            }
            radial(a, r0, r);
            Vec2 s = new Vec2(CX + ex * t, CY + ey * t);
            Seq<Vec2> pts = winding(rng, Seq.with(p, s), Math.min(wind, p.dst(s) * 0.2f), 4);
            for(int i = 0; i < pts.size - 1; i++) line(pts.get(i).x, pts.get(i).y, pts.get(i + 1).x, pts.get(i + 1).y, ROAD_R);
            stamp(s.x, s.y, 6f);
            g.spawn(Math.round(s.x), Math.round(s.y));
        }

        // дороги -> dark panels, стен на дорогах и воде нет
        float[] rr = noise(nr, W, H, 6, 1);
        short dp3 = b("dark-panel-3").id, dp4 = b("dark-panel-4").id, dp5 = b("dark-panel-5").id;
        for(int i = 0; i < n; i++){
            if(road[i]){
                floor[i] = rr[i] > 0.72f ? dp4 : rr[i] < 0.25f ? dp5 : dp3;
                block[i] = 0;
            }
            if(floor[i] == b.deep.id || floor[i] == b.shallow.id) block[i] = 0;
        }
        // по 8 соседям, чтобы не оставалось диагональных щелей; ставятся и на воде
        if(roadWalls){
            for(int y = 0; y < H; y++){
                for(int x = 0; x < W; x++){
                    int i = x + y * W;
                    if(road[i]) continue;
                    boolean edge = false;
                    for(int dy = -1; dy <= 1 && !edge; dy++){
                        for(int dx = -1; dx <= 1 && !edge; dx++){
                            edge = g.in(x + dx, y + dy) && road[(x + dx) + (y + dy) * W];
                        }
                    }
                    if(edge) block[i] = b.cityWall.id;
                }
            }
        }
        // руды и вулканы - не на дорогах
        OrePlacer placer = new OrePlacer(g, OrePlacer.identity, road, null);
        placer.ores(orePresets, nr, ores);
        placer.vents(orePresets, rng);

        road = null;
        RAD = ANG = SHAPE = null;
        GenMap out = g;
        g = null;
        return out;
    }

    /** "Радиус" формы города: апофема многоугольника (первая сторона смотрит по оси X), круг; без города - квадрат. */
    float shape(float dx, float dy){
        if(sides < 3) return Math.max(Math.abs(dx), Math.abs(dy));
        if(sideCos == null) return Mathf.len(dx, dy);
        float m = -Float.MAX_VALUE;
        for(int k = 0; k < sides; k++) m = Math.max(m, dx * sideCos[k] + dy * sideSin[k]);
        return m;
    }

    float gateAngle(int k){
        return (45f + k * 360f / gates) * Mathf.degRad;
    }

    void districtCore(float x, float y){
        stamp(x, y, 5f);
        g.core(Blocks.coreShard, Team.sharded, Math.round(x), Math.round(y));
    }

    // ---------------------------------------------------------------- castle: озеро, полярный лабиринт, замок

    void castle(Biome b, Rand nr, float rot, FloatSeq gateOut){
        int n = W * H;
        short[] floor = g.floor, block = g.block;
        FloatSeq radiiSeq = new FloatSeq();
        for(float r = LAKE_OUT + 12; r < Rw - 10; r += step) radiiSeq.add(r);
        if(radiiSeq.size < 3) throw new IllegalArgumentException("City is too small: increase map size or city radius");
        float[] radii = radiiSeq.toArray();

        // озеро и остров-замок
        float[] wobN = noise(nr, W, H, 20, 2);
        short darksand = b("darksand").id;
        for(int i = 0; i < n; i++){
            float r = RAD[i] + (wobN[i] - 0.5f) * 8;
            if(r > LAKE_IN && r < LAKE_OUT){
                floor[i] = (r < LAKE_IN + 3 || r > LAKE_OUT - 3 ? b.shallow : b.deep).id;
            }else if(r <= LAKE_IN){
                floor[i] = darksand;
            }
            if(RAD[i] >= CASTLE_WALL && RAD[i] < CASTLE_WALL + 3) block[i] = b.cityWall.id;
        }

        // каналы по границам секторов (между дорогами)
        for(int k = 0; k < canals; k++){
            int c = k * s0 / Math.max(canals, 1);
            float a = c * TAU / s0 + rot;
            for(int i = 0; i < n; i++){
                float d = mod(ANG[i] - a + Mathf.PI, TAU) - Mathf.PI;
                if(Math.abs(d) >= 0.5f || RAD[i] <= LAKE_OUT - 4 || SHAPE[i] >= Rw + 8) continue;
                float perp = Math.abs(d) * RAD[i] + Mathf.sin(RAD[i] / 23f + c) * 1.5f;
                if(perp < 5.5f){
                    floor[i] = b.shallow.id;
                    block[i] = 0;
                }
                if(perp < 3.5f) floor[i] = b.deep.id;
            }
        }

        // лабиринт города
        int[] sectors = sectorsFor(radii, s0, minArc);
        int last = radii.length - 1;
        Maze maze = Maze.polar(sectors);
        IntSet protect = new IntSet();
        int[] gateCells = new int[gates], bridgeCells = new int[bridges], coreCells = new int[cores];
        for(int k = 0; k < gates; k++) gateCells[k] = maze.id(last, cellAt(last, gateAngle(k), sectors, rot));
        for(int k = 0; k < bridges; k++){
            bridgeCells[k] = maze.id(0, cellAt(0, (90f + k * 360f / bridges) * Mathf.degRad, sectors, rot));
        }
        for(int k = 0; k < cores; k++){
            int ring = Math.min(CORE_RINGS[k % CORE_RINGS.length], last - 1);
            coreCells[k] = maze.id(ring, cellAt(ring, k * TAU / cores, sectors, rot));
        }
        protect.addAll(gateCells);
        protect.addAll(bridgeCells);
        protect.addAll(coreCells);
        drawPolar(maze, radii, maze.generate(rng, loops, trim, protect, dfs), rot);

        // замок
        float[] cradii = {18, 30, 42};
        int[] csec = {6, 12, 12};
        float crot = rng.nextFloat() * TAU;
        Maze cm = Maze.polar(csec);
        int entry = cm.id(0, rng.nextInt(6));
        int[] bridgeC = new int[bridges];
        IntSet cprotect = IntSet.with(entry);
        for(int k = 0; k < bridges; k++){
            bridgeC[k] = cm.id(2, cellAt(2, maze.centerAngle(bridgeCells[k], rot), csec, crot));
            cprotect.add(bridgeC[k]);
        }
        drawPolar(cm, cradii, cm.generate(rng, 0.05f, 2, cprotect, true), crot);
        radial(cm.centerAngle(entry, crot), 8, cradii[0]);

        // мосты через озеро
        for(int k = 0; k < bridges; k++){
            float a = maze.centerAngle(bridgeCells[k], rot);
            radial(a, cradii[2], radii[0]);
            arc(cradii[2], a, cm.centerAngle(bridgeC[k], crot));
        }

        for(int c : coreCells){
            Vec2 p = polar(radii[maze.ring[c]], maze.centerAngle(c, rot));
            districtCore(p.x, p.y);
        }
        for(int gc : gateCells) gateOut.add(radii[last], maze.centerAngle(gc, rot));
    }

    // ---------------------------------------------------------------- grid: квадратные кварталы

    void grid(FloatSeq gateOut){
        int half = (int)((Rw - 8) / step);
        if(half < 2) throw new IllegalArgumentException("City is too small for this step");
        int side = 2 * half + 1;
        int[] cellOf = new int[side * side];
        Arrays.fill(cellOf, -1);
        FloatSeq px = new FloatSeq(), py = new FloatSeq();
        for(int j = -half; j <= half; j++){
            for(int i = -half; i <= half; i++){
                if(shape(i * step, j * step) < Rw - 6){
                    cellOf[(i + half) + (j + half) * side] = px.size;
                    px.add(i * step);
                    py.add(j * step);
                }
            }
        }
        Maze m = new Maze(px.size);
        for(int j = 0; j < side; j++){
            for(int i = 0; i < side; i++){
                int c = cellOf[i + j * side];
                if(c < 0) continue;
                if(i + 1 < side && cellOf[i + 1 + j * side] >= 0) m.link(c, cellOf[i + 1 + j * side]);
                if(j + 1 < side && cellOf[i + (j + 1) * side] >= 0) m.link(c, cellOf[i + (j + 1) * side]);
            }
        }

        IntSet protect = IntSet.with(cellOf[half + half * side]);
        int[] gateCells = new int[gates];
        for(int k = 0; k < gates; k++){
            float a = gateAngle(k), ex = Mathf.cos(a), ey = Mathf.sin(a);
            int best = 0;
            float bv = -Float.MAX_VALUE;
            for(int c = 0; c < px.size; c++){
                float len = Mathf.len(px.get(c), py.get(c));
                //дальше всего по направлению ворот, при равенстве - ближе к лучу
                float v = px.get(c) * ex + py.get(c) * ey - Math.abs(px.get(c) * ey - py.get(c) * ex) * 0.5f;
                if(v > bv && len > 0){
                    bv = v;
                    best = c;
                }
            }
            gateCells[k] = best;
            protect.add(best);
        }
        IntSeq coreCells = new IntSeq();
        IntSeq candidates = new IntSeq();
        for(int c = 0; c < px.size; c++){
            if(Mathf.len(px.get(c), py.get(c)) >= step * 3 && !protect.contains(c)) candidates.add(c);
        }
        for(int i = candidates.size - 1; i > 0; i--) candidates.swap(i, rng.nextInt(i + 1));
        for(int k = 0; k < Math.min(cores, candidates.size); k++){
            coreCells.add(candidates.get(k));
            protect.add(candidates.get(k));
        }

        for(long e : m.generate(rng, loops, trim, protect, dfs)){
            int a = (int)(e >>> 32), c = (int)e;
            line(CX + px.get(a), CY + py.get(a), CX + px.get(c), CY + py.get(c), ROAD_R);
        }
        for(int i = 0; i < coreCells.size; i++){
            int c = coreCells.get(i);
            districtCore(CX + px.get(c), CY + py.get(c));
        }
        for(int c : gateCells){
            gateOut.add(Mathf.len(px.get(c), py.get(c)), mod(Mathf.atan2(px.get(c), py.get(c)), TAU));
        }
    }

    // ---------------------------------------------------------------- spiral: рукава, сходящиеся к центру

    void spiral(FloatSeq gateOut){
        float rOut = Rw - 8, rIn = 12f;
        //каждый рукав за виток уходит внутрь на gates * step: между соседними витками ровно step
        float pitch = gates * step;
        float turns = (rOut - rIn) / pitch;
        float dir = rng.chance(0.5) ? 1f : -1f;
        Seq<FloatSeq> arms = new Seq<>();
        for(int k = 0; k < gates; k++){
            float a0 = gateAngle(k);
            FloatSeq arm = new FloatSeq(); // пары (r, a)
            float th = 0, end = turns * TAU;
            Vec2 prev = polar(rOut, a0);
            arm.add(rOut, a0);
            while(th < end){
                float r = rOut - pitch * th / TAU;
                th += 0.6f / Math.max(r, 1f);
                float nrad = rOut - pitch * Math.min(th, end) / TAU, na = a0 + dir * Math.min(th, end);
                Vec2 p = polar(nrad, na);
                line(prev.x, prev.y, p.x, p.y, ROAD_R);
                prev = p;
                arm.add(nrad, na);
            }
            line(prev.x, prev.y, CX, CY, ROAD_R);
            arms.add(arm);
            gateOut.add(rOut, a0);
        }

        //перемычки к следующему витку внутрь (там на step ближе проходит соседний рукав)
        for(int s = 0; s < shortcuts; s++){
            FloatSeq arm = arms.get(rng.nextInt(arms.size));
            int pairs = arm.size / 2;
            int idx = (int)(pairs * rng.random(0.1f, 0.8f));
            float r = arm.get(idx * 2), a = arm.get(idx * 2 + 1);
            if(r - step > rIn) radial(a, r, r - step);
        }

        //ядра районов равномерно по длине рукавов
        int perArm = Mathf.ceil(cores / (float)Math.max(gates, 1));
        for(int k = 0; k < cores; k++){
            FloatSeq arm = arms.get(k % arms.size);
            int pairs = arm.size / 2;
            int idx = (int)(pairs * (k / arms.size + 1f) / (perArm + 1f));
            Vec2 p = polar(arm.get(idx * 2), arm.get(idx * 2 + 1));
            districtCore(p.x, p.y);
        }
    }

    // ---------------------------------------------------------------- serpentine: змейка в секторе каждых ворот

    void serpentine(FloatSeq gateOut){
        float wedge = TAU / gates, rOut = Rw - 8;
        //внутренний ряд, где дуга сектора ещё вмещает поворот
        float rMin = Math.max(24f, 3f * step / wedge);
        if(rOut - rMin < step) throw new IllegalArgumentException("City is too small for this step / gates count");
        IntSeq rowCount = new IntSeq();
        Seq<FloatSeq> rowsMid = new Seq<>();
        for(int k = 0; k < gates; k++){
            float c = gateAngle(k);
            gateOut.add(rOut, c);
            FloatSeq mids = new FloatSeq(); // пары (r, a) середин рядов
            float r = rOut, a = c;
            int side = rng.chance(0.5) ? -1 : 1, rows = 0;
            while(true){
                //отступ от границы сектора: соседние змейки на расстоянии ~step
                float m = step * 0.5f / r;
                float to = c + side * (wedge / 2f - m);
                arcBy(r, a, to - a);
                mids.add(r, (a + to) / 2f);
                rows++;
                a = to;
                if(r - step < rMin) break;
                radial(a, r, r - step);
                r -= step;
                side = -side;
            }
            arcBy(r, a, c - a);
            radial(c, r, 0f);
            rowCount.add(rows);
            rowsMid.add(mids);
        }

        int perArm = Mathf.ceil(cores / (float)Math.max(gates, 1));
        for(int k = 0; k < cores; k++){
            FloatSeq mids = rowsMid.get(k % gates);
            int rows = mids.size / 2;
            int row = Math.min(rows - 1, (int)(rows * (k / gates + 0.5f) / perArm));
            Vec2 p = polar(mids.get(row * 2), mids.get(row * 2 + 1));
            districtCore(p.x, p.y);
        }
    }

    // ---------------------------------------------------------------- рисование дорог

    Vec2 polar(float r, float a){
        return new Vec2(CX + r * Mathf.cos(a), CY + r * Mathf.sin(a));
    }

    void stamp(float x, float y, float r){
        int ir = Mathf.ceil(r), cx = Math.round(x), cy = Math.round(y);
        for(int dy = -ir; dy <= ir; dy++){
            for(int dx = -ir; dx <= ir; dx++){
                int px = cx + dx, py = cy + dy;
                if(dx * dx + dy * dy <= r * r && px >= 0 && py >= 0 && px < W && py < H) road[px + py * W] = true;
            }
        }
    }

    void line(float x0, float y0, float x1, float y1, float r){
        int n = Math.max(1, (int)(Mathf.dst(x0, y0, x1, y1) / 0.5f));
        for(int t = 0; t <= n; t++){
            float f = (float)t / n;
            stamp(x0 + (x1 - x0) * f, y0 + (y1 - y0) * f, r);
        }
    }

    /** Дуга по кратчайшему пути. */
    void arc(float r, float a0, float a1){
        arcBy(r, a0, mod(a1 - a0 + Mathf.PI, TAU) - Mathf.PI);
    }

    /** Дуга на угол d (со знаком, может быть больше PI). */
    void arcBy(float r, float a0, float d){
        int n = Math.max(1, (int)(Math.abs(d) * r / 0.5f));
        for(int t = 0; t <= n; t++){
            Vec2 p = polar(r, a0 + d * t / n);
            stamp(p.x, p.y, ROAD_R);
        }
    }

    void radial(float a, float r0, float r1){
        Vec2 p0 = polar(r0, a), p1 = polar(r1, a);
        line(p0.x, p0.y, p1.x, p1.y, ROAD_R);
    }

    void drawPolar(Maze m, float[] radii, Collection<Long> edges, float rot){
        for(long e : edges){
            int a = (int)(e >>> 32), c = (int)e;
            int i = m.ring[a], k = m.ring[c];
            float aa = m.centerAngle(a, rot), bb = m.centerAngle(c, rot);
            arc(radii[i], aa, bb);
            if(i != k) radial(bb, radii[i], radii[k]);
        }
    }

    static int[] sectorsFor(float[] radii, int s0, float minArc){
        int[] out = new int[radii.length];
        int s = s0;
        for(int i = 0; i < radii.length; i++){
            if(radii[i] * TAU / (2 * s) >= minArc) s *= 2;
            out[i] = s;
        }
        return out;
    }

    static int cellAt(int ring, float ang, int[] sectors, float rot){
        int s = sectors[ring];
        return (int)(mod(ang - rot, TAU) / (TAU / s)) % s;
    }

    // ---------------------------------------------------------------- лабиринт

    /** Лабиринт на графе ячеек; рёбра - long (min << 32 | max). Для полярного: ячейка (кольцо, сектор). */
    static class Maze{
        final IntSeq[] adj;
        final int count;
        int[] sectors, offset, ring, idx;

        Maze(int count){
            this.count = count;
            adj = new IntSeq[count];
            for(int i = 0; i < count; i++) adj[i] = new IntSeq();
        }

        static Maze polar(int[] sectors){
            int c = 0;
            int[] offset = new int[sectors.length];
            for(int i = 0; i < sectors.length; i++){
                offset[i] = c;
                c += sectors[i];
            }
            Maze m = new Maze(c);
            m.sectors = sectors;
            m.offset = offset;
            m.ring = new int[c];
            m.idx = new int[c];
            for(int i = 0; i < sectors.length; i++){
                int s = sectors[i];
                for(int j = 0; j < s; j++){
                    m.ring[m.id(i, j)] = i;
                    m.idx[m.id(i, j)] = j;
                    if(s > 1) m.link(m.id(i, j), m.id(i, (j + 1) % s));
                    if(i + 1 < sectors.length){
                        int f = sectors[i + 1] / s;
                        for(int k = j * f; k < j * f + f; k++) m.link(m.id(i, j), offset[i + 1] + k);
                    }
                }
            }
            return m;
        }

        int id(int i, int j){
            return offset[i] + j;
        }

        float centerAngle(int cell, float rot){
            return (idx[cell] + 0.5f) * TAU / sectors[ring[cell]] + rot;
        }

        void link(int a, int b){
            adj[a].add(b);
            adj[b].add(a);
        }

        static long key(int a, int b){
            return a < b ? ((long)a << 32) | b : ((long)b << 32) | a;
        }

        Set<Long> generate(Rand rng, float loops, int trim, IntSet protect, boolean dfs){
            Set<Long> edges = new LinkedHashSet<>();
            boolean[] seen = new boolean[count];
            int start = rng.nextInt(count);
            seen[start] = true;
            IntSeq nb = new IntSeq();
            if(dfs){ // длинные коридоры
                IntSeq stack = IntSeq.with(start);
                while(!stack.isEmpty()){
                    int cur = stack.peek();
                    nb.clear();
                    for(int i = 0; i < adj[cur].size; i++) if(!seen[adj[cur].get(i)]) nb.add(adj[cur].get(i));
                    if(nb.isEmpty()){
                        stack.pop();
                        continue;
                    }
                    int nx = nb.get(rng.nextInt(nb.size));
                    seen[nx] = true;
                    edges.add(key(cur, nx));
                    stack.add(nx);
                }
            }else{ // Прим: много развилок
                LongSeq front = new LongSeq();
                for(int i = 0; i < adj[start].size; i++) front.add(((long)start << 32) | adj[start].get(i));
                while(!front.isEmpty()){
                    int pick = rng.nextInt(front.size);
                    long e = front.get(pick);
                    front.set(pick, front.peek());
                    front.pop();
                    int a = (int)(e >>> 32), b = (int)e;
                    if(seen[b]) continue;
                    seen[b] = true;
                    edges.add(key(a, b));
                    for(int i = 0; i < adj[b].size; i++) if(!seen[adj[b].get(i)]) front.add(((long)b << 32) | adj[b].get(i));
                }
            }

            Set<Long> all = new LinkedHashSet<>();
            for(int a = 0; a < count; a++) for(int i = 0; i < adj[a].size; i++) all.add(key(a, adj[a].get(i)));
            all.removeAll(edges);
            ArrayList<Long> extra = new ArrayList<>(all);
            Collections.shuffle(extra, rng);
            edges.addAll(extra.subList(0, Math.min(extra.size(), (int)(loops * count))));

            for(int t = 0; t < trim; t++){ // обрезаем тупики
                int[] deg = new int[count];
                for(long e : edges){
                    deg[(int)(e >>> 32)]++;
                    deg[(int)e]++;
                }
                boolean any = false;
                boolean[] leaf = new boolean[count];
                for(int c = 0; c < count; c++){
                    if(deg[c] == 1 && !protect.contains(c)){
                        leaf[c] = true;
                        any = true;
                    }
                }
                if(!any) break;
                edges.removeIf(e -> leaf[(int)(e >>> 32)] || leaf[(int)(long)e]);
            }
            return edges;
        }
    }
}
