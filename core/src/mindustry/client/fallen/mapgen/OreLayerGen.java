package mindustry.client.fallen.mapgen;

import arc.math.*;
import arc.util.*;
import mindustry.client.fallen.mapgen.NoiseGen.*;
import mindustry.world.*;
import mindustry.world.blocks.environment.*;
import mindustry.world.blocks.storage.*;

import static mindustry.Vars.*;

/**
 * Руды поверх карты, открытой в редакторе или в "Редактировать в игре": меняются только руды, ресурсные полы/стены
 * и вулканы по правилам включённых пресетов. Постройки не трогаются. В редакторе применение - одна операция Ctrl+Z.
 */
public class OreLayerGen{
    public int seed = 1;
    /** включённые пресеты руд (бит i = OrePreset.all().get(i)); 0 - только очистить старые руды */
    public int orePresets = 1;
    public float ores = 1f;
    /** снять все руды (в полу и в стенах) перед генерацией - в области и её симметричных копиях */
    public boolean clear = true;
    /** симметрия по ядрам на карте (PvP); иначе sym */
    public boolean autoSym = true;
    public Sym sym = Sym.none;

    /** Симметрия, которую даст autoSym для текущей карты. */
    public Sym currentSym(){
        return autoSym ? detectSym() : sym;
    }

    /** Копия текущей карты с новыми рудами; region = {x0, y0, x1, y1} включительно или null (вся карта). */
    public GenMap generate(@Nullable int[] region){
        Tiles tiles = world.tiles;
        int w = tiles.width, h = tiles.height, n = w * h;
        Sym s = currentSym();
        if(s == Sym.rot4 && w != h) s = Sym.rot2;
        Sym fs = s;
        OrePlacer.Orbit orbit = (x, y, ox, oy) -> fs.orbit(x, y, w, h, ox, oy);

        GenMap g = new GenMap(w, h);
        //под постройками ничего не будет
        boolean[] built = new boolean[n];
        boolean[] area = region == null ? null : new boolean[n];
        for(int i = 0; i < n; i++){
            Tile t = tiles.geti(i);
            g.floor[i] = t.floorID();
            g.ore[i] = t.overlayID();
            g.extra[i] = t.extraData;
            Block bl = t.block();
            if(bl.hasBuilding() || bl.synthetic()){
                built[i] = true;
            }else{
                g.block[i] = bl.id;
            }
            if(t.build instanceof CoreBlock.CoreBuild core && t.isCenter()) g.core(t.block(), core.team, t.x, t.y);
            if(area != null){
                int x = i % w, y = i / w;
                area[i] = x >= region[0] && x <= region[2] && y >= region[1] && y <= region[3];
            }
        }
        if(clear){
            int[] ox = new int[4], oy = new int[4];
            for(int i = 0; i < n; i++){
                if(area != null && !area[i]) continue;
                int c = orbit.get(i % w, i / w, ox, oy);
                for(int k = 0; k < c; k++){
                    int j = ox[k] + oy[k] * w;
                    if(tiles.geti(j).overlay() instanceof OreBlock) g.ore[j] = 0;
                }
            }
        }

        OrePlacer placer = new OrePlacer(g, orbit, built, area);
        placer.ores(orePresets, new Rand(seed * 7919L + 13), ores);
        placer.vents(orePresets, new Rand(seed));
        return g;
    }

    /**
     * Симметрия по ядрам: первая, при которой каждое ядро переходит в ядро (с точностью до 3 тайлов).
     * Меньше двух ядер или все одной команды - без симметрии.
     */
    public static Sym detectSym(){
        Tiles tiles = world.tiles;
        if(tiles == null) return Sym.none;
        int w = tiles.width, h = tiles.height;
        arc.struct.Seq<Tile> cores = new arc.struct.Seq<>();
        for(Tile t : tiles){
            if(t.build instanceof CoreBlock.CoreBuild && t.isCenter()) cores.add(t);
        }
        if(cores.size < 2 || cores.allMatch(c -> c.team() == cores.first().team())) return Sym.none;
        int[] ox = new int[4], oy = new int[4];
        for(Sym s : new Sym[]{Sym.mirrorX, Sym.mirrorY, Sym.rot2, Sym.mirrorXY, Sym.rot4}){
            if(s == Sym.rot4 && w != h) continue;
            boolean ok = true;
            for(Tile c : cores){
                int m = s.orbit(c.x, c.y, w, h, ox, oy);
                for(int k = 1; k < m && ok; k++){
                    int kx = ox[k], ky = oy[k];
                    ok = cores.contains(o -> Math.max(Math.abs(o.x - kx), Math.abs(o.y - ky)) <= 3);
                }
                if(!ok) break;
            }
            if(ok) return s;
        }
        return Sym.none;
    }

    /** Переносит в карту только отличия по полу, руде и стенам (не постройки); в редакторе - одной операцией отмены. */
    public static void apply(GenMap g){
        Tiles tiles = world.tiles;
        if(tiles.width != g.w || tiles.height != g.h) throw new IllegalStateException("Map size changed");
        for(int i = 0; i < g.w * g.h; i++){
            Tile t = tiles.geti(i);
            Block bl = t.block();
            if(!bl.hasBuilding() && !bl.synthetic() && t.blockID() != g.block[i]) t.setBlock(content.block(g.block[i]));
            if(t.floorID() != g.floor[i]) t.setFloor(content.block(g.floor[i]).asFloor());
            if(t.overlayID() != g.ore[i]) t.setOverlay(content.block(g.ore[i]));
        }
        if(editor != null) editor.flushOp();
    }
}
