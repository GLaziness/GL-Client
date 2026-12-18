package mindustry.client.fallen.mapgen;

import arc.math.*;
import arc.math.geom.*;
import arc.struct.*;
import mindustry.content.*;
import mindustry.editor.*;
import mindustry.game.*;
import mindustry.world.*;
import mindustry.world.blocks.environment.*;

import java.util.*;

import static mindustry.Vars.*;

/** Результат генерации: id пола/руды/стены по тайлам (индекс x + y * w) + ядра. Применяется в редактор целиком. */
public class GenMap{
    public static final float TAU = Mathf.PI2;

    public final int w, h;
    public final short[] floor, ore, block;
    /** tile.extraData (цвет для colored-floor / colored-wall), 0 - не задан */
    public final int[] extra;
    public final Seq<CoreSpot> cores = new Seq<>();

    public static class CoreSpot{
        public final Block block;
        public final Team team;
        public final int x, y;

        public CoreSpot(Block block, Team team, int x, int y){
            this.block = block;
            this.team = team;
            this.x = x;
            this.y = y;
        }
    }

    public GenMap(int w, int h){
        this.w = w;
        this.h = h;
        floor = new short[w * h];
        ore = new short[w * h];
        block = new short[w * h];
        extra = new int[w * h];
        Arrays.fill(floor, Blocks.stone.id);
    }

    public boolean in(int x, int y){
        return x >= 0 && y >= 0 && x < w && y < h;
    }

    public void core(Block core, Team team, int x, int y){
        cores.add(new CoreSpot(core, team, x, y));
    }

    public void spawn(int x, int y){
        if(in(x, y)) ore[x + y * w] = Blocks.spawn.id;
    }

    /** Заменяет карту в редакторе (теги/правила сохраняются, история undo очищается). */
    public void apply(){
        editor.clearOp();
        editor.load(() -> {
            Tiles tiles = world.resize(w, h);
            for(int y = 0; y < h; y++){
                for(int x = 0; x < w; x++){
                    int i = x + y * w;
                    Tile tile = new EditorTile(x, y, floor[i], ore[i], block[i]);
                    if(extra[i] != 0) tile.extraData = extra[i];
                    tiles.set(x, y, tile);
                }
            }
            for(CoreSpot c : cores){
                if(in(c.x, c.y)) tiles.getn(c.x, c.y).setBlock(c.block, c.team, 0);
            }
        });
        editor.renderer.resize(w, h);
    }

    // ---------------------------------------------------------------- блоки окружения

    public static Block b(String name){
        Block b = content.block(name);
        return b == null ? Blocks.stone : b;
    }

    /** Все полы окружения (без оверлеев, воздуха, космоса, вулканов 3x3 и colored-floor - ему нужен цвет в extraData). */
    public static Seq<Block> envFloors(){
        return content.blocks().select(b -> b instanceof Floor f && !f.isOverlay() && !f.isAir() && !(f instanceof EmptyFloor) && !(f instanceof ColoredFloor) && !(f instanceof SteamVent) && !f.solid && f.mapColor.a > 0.01f);
    }

    /** Все статичные стены и деревья-стены (без colored-wall). */
    public static Seq<Block> envWalls(){
        return content.blocks().select(b -> b instanceof StaticWall && !(b instanceof ColoredWall) && b.mapColor.a > 0.01f);
    }

    // ---------------------------------------------------------------- шум и квантили

    /** Value-noise из нескольких октав со smoothstep-интерполяцией, значения ~[0, 1]. */
    public static float[] noise(Rand r, int w, int h, float scale, int octaves){
        float[] out = new float[w * h];
        float amp = 1f, tot = 0f;
        int[] x0 = new int[w];
        float[] fx = new float[w];
        for(int o = 0; o < octaves; o++){
            float s = scale / (1 << o);
            int gw = (int)(w / s) + 3, gh = (int)(h / s) + 3;
            float[] g = new float[gw * gh];
            for(int i = 0; i < g.length; i++) g[i] = r.nextFloat();
            for(int x = 0; x < w; x++){
                float xs = x / s;
                x0[x] = (int)xs;
                float f = xs - x0[x];
                fx[x] = f * f * (3 - 2 * f);
            }
            for(int y = 0; y < h; y++){
                float ys = y / s;
                int y0 = (int)ys;
                float fy = ys - y0;
                fy = fy * fy * (3 - 2 * fy);
                int r0 = y0 * gw, r1 = r0 + gw;
                for(int x = 0; x < w; x++){
                    int c = x0[x];
                    float f = fx[x];
                    float top = g[r0 + c] * (1 - f) + g[r0 + c + 1] * f;
                    float bot = g[r1 + c] * (1 - f) + g[r1 + c + 1] * f;
                    out[x + y * w] += amp * (top * (1 - fy) + bot * fy);
                }
            }
            tot += amp;
            amp *= 0.5f;
        }
        for(int i = 0; i < out.length; i++) out[i] /= tot;
        return out;
    }

    /** Квантили массива (по маске, если не null). На больших картах считаются по выборке. */
    public static float[] quantiles(float[] a, boolean[] mask, float... qs){
        FloatSeq vals = new FloatSeq();
        int count = 0;
        for(int i = 0; i < a.length; i++) if(mask == null || mask[i]) count++;
        int step = Math.max(1, count / 250_000);
        int k = 0;
        for(int i = 0; i < a.length; i++){
            if(mask == null || mask[i]){
                if(k++ % step == 0) vals.add(a[i]);
            }
        }
        float[] out = new float[qs.length];
        if(vals.isEmpty()) return out;
        float[] s = vals.toArray();
        Arrays.sort(s);
        for(int i = 0; i < qs.length; i++){
            out[i] = s[Mathf.clamp((int)(qs[i] * (s.length - 1)), 0, s.length - 1)];
        }
        return out;
    }

    public static float quantile(float[] a, float q){
        return quantiles(a, null, q)[0];
    }

    /** Внутренние точки linspace(0, 1, n + 1): границы n равных по площади полос. */
    public static float[] bands(int n){
        float[] q = new float[Math.max(0, n - 1)];
        for(int i = 0; i < q.length; i++) q[i] = (i + 1f) / n;
        return q;
    }

    /** Как np.digitize: число порогов, которые <= v. */
    public static int digitize(float v, float[] thresholds){
        int k = 0;
        while(k < thresholds.length && thresholds[k] <= v) k++;
        return k;
    }

    public static float mod(float a, float m){
        float r = a % m;
        return r < 0 ? r + m : r;
    }

    /** Ломаная со случайными смещениями середин (извилистая дорога). */
    public static Seq<Vec2> winding(Rand rng, Seq<Vec2> pts, float disp, int levels){
        for(int l = 0; l < levels; l++){
            Seq<Vec2> out = new Seq<>();
            out.add(pts.first());
            for(int i = 0; i < pts.size - 1; i++){
                Vec2 a = pts.get(i), c = pts.get(i + 1);
                float len = Math.max(a.dst(c), 0.001f);
                float nx = -(c.y - a.y) / len, ny = (c.x - a.x) / len;
                float o = rng.random(-disp, disp);
                out.add(new Vec2((a.x + c.x) / 2f + nx * o, (a.y + c.y) / 2f + ny * o), c);
            }
            pts = out;
            disp *= 0.5f;
        }
        return pts;
    }
}
