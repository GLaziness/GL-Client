package mindustry.client.fallen.mapgen;

import arc.math.*;
import arc.math.geom.*;
import arc.struct.*;
import mindustry.content.*;
import mindustry.game.*;
import mindustry.world.*;
import mindustry.world.blocks.environment.*;

import static mindustry.Vars.*;
import static mindustry.client.fallen.mapgen.GenMap.*;

/** Шумовая карта: выживание (ядро в центре, спавны по краям) или PvP (симметрия, ядро на каждую копию). */
public class NoiseGen{
    public enum Sym{
        none(1), mirrorX(2), mirrorY(2), rot2(2), mirrorXY(4), rot4(4);

        public final int copies;

        Sym(int copies){
            this.copies = copies;
        }

        /** Все симметричные копии точки на карте w x h (порядок одинаковый для любой точки = номер команды). */
        public int orbit(int x, int y, int w, int h, int[] ox, int[] oy){
            ox[0] = x;
            oy[0] = y;
            switch(this){
                case mirrorX -> set(ox, oy, 1, w - 1 - x, y);
                case mirrorY -> set(ox, oy, 1, x, h - 1 - y);
                case rot2 -> set(ox, oy, 1, w - 1 - x, h - 1 - y);
                case mirrorXY -> {
                    set(ox, oy, 1, w - 1 - x, y);
                    set(ox, oy, 2, w - 1 - x, h - 1 - y);
                    set(ox, oy, 3, x, h - 1 - y);
                }
                case rot4 -> {
                    set(ox, oy, 1, w - 1 - y, x);
                    set(ox, oy, 2, w - 1 - x, h - 1 - y);
                    set(ox, oy, 3, y, h - 1 - x);
                }
                default -> {}
            }
            return copies;
        }

        static void set(int[] ox, int[] oy, int k, int x, int y){
            ox[k] = x;
            oy[k] = y;
        }
    }

    public int width = 300, height = 300, seed = 1, biome = 0;
    /** масштаб рельефа (крупность пятен) */
    public float scale = 60f;
    /** доли площади: стены, вода; множитель количества руды */
    public float walls = 0.2f, water = 0.08f, ores = 1f;
    public Sym sym = Sym.none;
    /** выживание: количество спавнов */
    public int spawns = 2;
    /** прорезать дороги (спавн -> ядро, ядро -> центр) */
    public boolean paths = true;
    /** включённые пресеты руд: бит i = OrePreset.all().get(i); 0 - без руды */
    public int orePresets = 1;

    int w, h;
    GenMap g;
    final int[] ox = new int[4], oy = new int[4];

    /** Все симметричные копии точки -> ox/oy. */
    int orbit(int x, int y){
        return sym.orbit(x, y, w, h, ox, oy);
    }

    public GenMap generate(){
        w = width;
        h = sym == Sym.rot4 ? width : height;
        int n = w * h;
        g = new GenMap(w, h);
        Rand rng = new Rand(seed), nr = new Rand(seed * 7919L + 13);
        Biome b = Biome.get(biome);
        short[] floor = g.floor, ore = g.ore, block = g.block;

        // рельеф, вода, стены
        float[] n1 = noise(nr, w, h, scale, 4), n2 = noise(nr, w, h, scale * 0.6f, 3), n3 = noise(nr, w, h, scale * 0.4f, 2);
        float[] q = quantiles(n1, null, bands(b.floors.size));
        float[] wq = quantiles(n1, null, water, water * 0.5f);
        float wallQ = quantile(n2, 1f - walls);
        for(int i = 0; i < n; i++){
            boolean wet = water > 0 && n1[i] < wq[0];
            Block f = b.floors.get(digitize(n1[i], q));
            if(wet) f = n1[i] < wq[1] ? b.deep : b.shallow;
            floor[i] = f.id;
            if(walls > 0 && b.walls.any() && !wet && n2[i] > wallQ){
                block[i] = b.walls.get(Math.min(b.walls.size - 1, (int)(n3[i] * b.walls.size))).id;
            }
        }

        // руды по правилам пресета
        OrePlacer placer = new OrePlacer(g, (x, y, ax, ay) -> sym.orbit(x, y, w, h, ax, ay), null, null);
        placer.ores(orePresets, nr, ores);

        // симметрия: каждый тайл берёт значения у копии с минимальным индексом
        if(sym != Sym.none){
            for(int y = 0; y < h; y++){
                for(int x = 0; x < w; x++){
                    int c = orbit(x, y), i = x + y * w, m = i;
                    for(int k = 1; k < c; k++) m = Math.min(m, ox[k] + oy[k] * w);
                    if(m != i){
                        floor[i] = floor[m];
                        ore[i] = ore[m];
                        block[i] = block[m];
                    }
                }
            }
        }

        // ядра
        int cx, cy;
        if(sym == Sym.none){
            cx = w / 2;
            cy = h / 2;
        }else{
            int mx = Math.max(20, (int)(w * 0.13f)), my = Math.max(20, (int)(h * 0.13f));
            cx = sym == Sym.mirrorY ? w / 2 : mx;
            cy = sym == Sym.mirrorX ? h / 2 : my;
        }
        int teams = orbit(cx, cy);
        for(int k = 0; k < teams; k++){
            g.core(Blocks.coreShard, Team.get(k + 1), ox[k], oy[k]);
        }
        clear(cx, cy, 12f, b, true);

        // дороги
        if(sym == Sym.none){
            for(int s = 0; s < spawns; s++){
                float a = (s + rng.random(0.15f, 0.85f)) * TAU / Math.max(spawns, 1);
                float ex = Mathf.cos(a), ey = Mathf.sin(a);
                float t = Math.min(ex != 0 ? (w / 2f - 10) / Math.abs(ex) : Float.MAX_VALUE, ey != 0 ? (h / 2f - 10) / Math.abs(ey) : Float.MAX_VALUE);
                int sx = Mathf.clamp(Math.round(w / 2f + ex * t), 2, w - 3), sy = Mathf.clamp(Math.round(h / 2f + ey * t), 2, h - 3);
                if(paths) carvePath(rng, sx, sy, cx, cy, b);
                clear(sx, sy, 6f, b, false);
                g.spawn(sx, sy);
            }
        }else if(paths){
            carvePath(rng, cx, cy, w / 2, h / 2, b);
        }
        placer.vents(orePresets, rng);
        return g;
    }

    /** Извилистая дорога: снимает стены, глубокую воду делает мелкой. Рисуется во всех симметричных копиях. */
    void carvePath(Rand rng, int x0, int y0, int x1, int y1, Biome b){
        Vec2 s = new Vec2(x0, y0), e = new Vec2(x1, y1);
        Seq<Vec2> pts = winding(rng, Seq.with(s, e), s.dst(e) * 0.15f, 4);
        for(int i = 0; i < pts.size - 1; i++){
            Vec2 p0 = pts.get(i), p1 = pts.get(i + 1);
            int steps = Math.max(1, (int)(p0.dst(p1) / 1.5f));
            for(int t = 0; t <= steps; t++){
                float f = (float)t / steps;
                clear(Math.round(Mathf.lerp(p0.x, p1.x, f)), Math.round(Mathf.lerp(p0.y, p1.y, f)), 2.6f, b, false);
            }
        }
    }

    /** Снимает стены в круге; dry = ещё и убирает воду (под ядро). */
    void clear(int cx, int cy, float r, Biome b, boolean dry){
        int ir = Mathf.ceil(r);
        for(int dy = -ir; dy <= ir; dy++){
            for(int dx = -ir; dx <= ir; dx++){
                if(dx * dx + dy * dy > r * r) continue;
                int c = orbit(cx + dx, cy + dy);
                for(int k = 0; k < c; k++){
                    if(!g.in(ox[k], oy[k])) continue;
                    int i = ox[k] + oy[k] * w;
                    g.block[i] = 0;
                    //руда в стене без стены не нужна
                    if(content.block(g.ore[i]) instanceof OreBlock o && o.wallOre) g.ore[i] = 0;
                    Floor f = (Floor)content.block(g.floor[i]);
                    if(dry && f.isLiquid){
                        g.floor[i] = b.floors.first().id;
                        g.ore[i] = 0;
                    }else if(f.isDeep()){
                        g.floor[i] = b.shallow.id;
                    }
                }
            }
        }
    }
}
