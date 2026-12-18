package mindustry.client.fallen.mapgen;

import arc.graphics.*;
import arc.struct.*;
import mindustry.content.*;
import mindustry.world.*;
import mindustry.world.blocks.environment.*;

import java.util.*;

/**
 * Картинка любого размера -> ландшафт заданного размера: усреднение пикселей + ближайший по цвету (CIELAB) пол/стена.
 * exact: каждый тайл - colored-floor/colored-wall с точным цветом; где стена, решает тот же подбор по палитре.
 */
public class ImageGen{
    public boolean walls = true, liquids = true, exact = false;

    public GenMap generate(Pixmap src, int w, int h){
        Seq<Block> floors = GenMap.envFloors().select(b -> liquids || !b.asFloor().isLiquid);
        Seq<Block> all = new Seq<>(floors);
        if(walls) all.addAll(GenMap.envWalls());
        float[][] labs = new float[all.size][];
        for(int i = 0; i < all.size; i++){
            Color c = all.get(i).mapColor;
            labs[i] = lab(c.r, c.g, c.b);
        }

        // кэш по цвету 5:5:5 бит; отдельно ближайший пол (для пола под стеной)
        short[] nearAll = new short[1 << 15], nearFloor = new short[1 << 15];
        Arrays.fill(nearAll, (short)-1);

        GenMap g = new GenMap(w, h);
        int sw = src.width, sh = src.height;
        for(int ty = 0; ty < h; ty++){
            int y0 = (int)((long)ty * sh / h), y1 = Math.max(y0 + 1, (int)((long)(ty + 1) * sh / h));
            for(int tx = 0; tx < w; tx++){
                int x0 = (int)((long)tx * sw / w), x1 = Math.max(x0 + 1, (int)((long)(tx + 1) * sw / w));
                long r = 0, gg = 0, bb = 0, a = 0, cnt = 0;
                for(int y = y0; y < y1; y++){
                    for(int x = x0; x < x1; x++){
                        int c = src.get(x, y);
                        int ca = c & 0xff;
                        r += (c >>> 24) * ca;
                        gg += ((c >>> 16) & 0xff) * ca;
                        bb += ((c >>> 8) & 0xff) * ca;
                        a += ca;
                        cnt++;
                    }
                }
                //прозрачное остаётся камнем
                if(a == 0 || a < cnt * 128) continue;
                int key = (int)(r / a >> 3) << 10 | (int)(gg / a >> 3) << 5 | (int)(bb / a >> 3);
                if(nearAll[key] < 0){
                    float[] l = lab(((key >> 10) * 8 + 4) / 255f, (((key >> 5) & 31) * 8 + 4) / 255f, ((key & 31) * 8 + 4) / 255f);
                    nearAll[key] = all.get(nearest(labs, all.size, l)).id;
                    nearFloor[key] = floors.get(nearest(labs, floors.size, l)).id;
                }
                //картинка сверху вниз, тайлы снизу вверх
                int i = tx + (h - 1 - ty) * w;
                boolean wall = nearAll[key] != nearFloor[key];
                if(exact){
                    //альфа-байт = флаг "не рисовать границы между разными цветами"
                    g.extra[i] = (int)(r / a) << 24 | (int)(gg / a) << 16 | (int)(bb / a) << 8 | ColoredFloor.flagIgnoreDifferentColor;
                    g.floor[i] = Blocks.coloredFloor.id;
                    if(wall) g.block[i] = Blocks.coloredWall.id;
                }else{
                    if(wall) g.block[i] = nearAll[key];
                    g.floor[i] = nearFloor[key];
                }
            }
        }
        return g;
    }

    /** floors идут первыми в labs, поэтому поиск по первым count даёт только полы. */
    static int nearest(float[][] labs, int count, float[] l){
        int best = 0;
        float bd = Float.MAX_VALUE;
        for(int i = 0; i < count; i++){
            float dl = labs[i][0] - l[0], da = labs[i][1] - l[1], db = labs[i][2] - l[2];
            float d = dl * dl + da * da + db * db;
            if(d < bd){
                bd = d;
                best = i;
            }
        }
        return best;
    }

    static float[] lab(float r, float g, float b){
        r = lin(r);
        g = lin(g);
        b = lin(b);
        float x = (r * 0.4124f + g * 0.3576f + b * 0.1805f) / 0.95047f;
        float y = r * 0.2126f + g * 0.7152f + b * 0.0722f;
        float z = (r * 0.0193f + g * 0.1192f + b * 0.9505f) / 1.08883f;
        x = f(x);
        y = f(y);
        z = f(z);
        return new float[]{116f * y - 16f, 500f * (x - y), 200f * (y - z)};
    }

    static float lin(float c){
        return c <= 0.04045f ? c / 12.92f : (float)Math.pow((c + 0.055f) / 1.055f, 2.4f);
    }

    static float f(float t){
        return t > 0.008856f ? (float)Math.cbrt(t) : 7.787f * t + 16f / 116f;
    }
}
