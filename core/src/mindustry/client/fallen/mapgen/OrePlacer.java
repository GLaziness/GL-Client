package mindustry.client.fallen.mapgen;

import arc.graphics.*;
import arc.math.*;
import arc.math.geom.*;
import arc.struct.*;
import arc.util.*;
import mindustry.content.*;
import mindustry.world.*;
import mindustry.world.blocks.environment.*;

import static mindustry.Vars.*;
import static mindustry.client.fallen.mapgen.GenMap.*;

/**
 * Руды, ресурсные полы/стены и вулканы по пресету руд - общее для шумовых и TD карт и генератора руд.
 * Симметрия: правила выбирают тайлы только в "своей" копии карты (минимальный индекс среди копий), остальные копии
 * получают то же самое, если тайл там подходит (не постройка, есть/нет стены и т.п.).
 */
public class OrePlacer{
    /** Симметричные копии точки: заполняет ox/oy, возвращает их число (первая - сама точка). */
    public interface Orbit{
        int get(int x, int y, int[] ox, int[] oy);
    }

    public static final Orbit identity = (x, y, ox, oy) -> {
        ox[0] = x;
        oy[0] = y;
        return 1;
    };

    final GenMap g;
    final Orbit orbit;
    /** тайлы, которые трогать нельзя совсем (дороги TD, постройки); может быть null */
    final @Nullable boolean[] forbid;
    /** область генерации: исходные тайлы выбираются только в ней (копии по симметрии - где угодно); null = вся карта */
    final @Nullable boolean[] area;
    final int[] ox = new int[4], oy = new int[4], cx = new int[4], cy = new int[4];
    /** тайлы, уже занятые правилами (общие для всех пресетов одной генерации) */
    boolean[] used;

    public OrePlacer(GenMap g, Orbit orbit, @Nullable boolean[] forbid, @Nullable boolean[] area){
        this.g = g;
        this.orbit = orbit;
        this.forbid = forbid;
        this.area = area;
    }

    boolean forbidden(int i){
        return forbid != null && forbid[i];
    }

    /** Исходный тайл: в области и с минимальным индексом среди своих копий. */
    boolean base(int i){
        if(area != null && !area[i]) return false;
        int c = orbit.get(i % g.w, i / g.w, ox, oy);
        for(int k = 1; k < c; k++) if(ox[k] + oy[k] * g.w < i) return false;
        return true;
    }

    /** Руды всех включённых пресетов (маска) по порядку пресетов; тайлы, занятые одним, другим не достаются. */
    public void ores(int mask, Rand nr, float mult){
        for(OrePreset op : OrePreset.selected(mask)) ores(op, nr, mult);
    }

    /** Вулканы всех включённых пресетов. */
    public void vents(int mask, Rand rng){
        for(OrePreset op : OrePreset.selected(mask)) vents(op, rng);
    }

    /**
     * Правила по порядку (раньше = приоритетнее): каждое на своей поверхности. Ставятся отдельные пятна:
     * поперечник каждого - случайно от scale до scaleTo тайлов (края неровные), центры - случайные подходящие тайлы,
     * пока не наберётся amount..amountTo процентов подходящей поверхности (mult - общий множитель)
     * или не кончится лимит patches (0 - без лимита).
     */
    public void ores(OrePreset op, Rand nr, float mult){
        int n = g.w * g.h, w = g.w;
        if(used == null) used = new boolean[n];
        boolean[] edge = null, isBase = new boolean[n], mark = new boolean[n];
        for(int i = 0; i < n; i++) isBase[i] = base(i);
        IntSeq cand = new IntSeq();
        IntQueue queue = new IntQueue();
        for(OrePreset.Rule rule : op.rules){
            OrePreset.Kind kind = rule.kind();
            //вулканы - отдельно, после всех руд
            if(kind == OrePreset.Kind.vent) continue;
            float lo = Math.min(rule.amount, rule.amountTo), hi = Math.max(rule.amount, rule.amountTo);
            float frac = Math.min(nr.random(lo, hi) / 100f * mult, 0.95f);
            float d0 = Math.max(Math.min(rule.scale, rule.scaleTo), 1f), d1 = Math.max(Math.max(rule.scale, rule.scaleTo), 1f);
            if(frac <= 0 || kind == null) continue;
            if(kind.onWall && edge == null) edge = edgeWalls();
            IntSet surf = new IntSet();
            for(Block s : rule.surfaces) surf.add(s.id);

            java.util.Arrays.fill(mark, false);
            cand.clear();
            for(int i = 0; i < n; i++){
                if(isBase[i] && eligible(i, kind, edge, surf, rule.exclude, used)) cand.add(i);
            }
            int target = Math.round(cand.size * frac);
            float[] rough = noise(nr, g.w, g.h, Math.max(2.5f, d0 * 0.35f), 2);
            if(target < 1) continue;
            //центры пятен - в случайном порядке
            for(int k = cand.size - 1; k > 0; k--) cand.swap(k, nr.nextInt(k + 1));

            int placed = 0, patches = 0;
            for(int ci = 0; ci < cand.size && placed < target && (rule.patches <= 0 || patches < rule.patches); ci++){
                int c = cand.get(ci);
                if(mark[c]) continue;
                float r = Math.max(nr.random(d0, d1) / 2f, 0.5f);
                int x0 = c % w, y0 = c / w, got = 1;
                //заливка от центра: круг радиуса r с неровным краем, пятно всегда цельное
                //(у стен - по 8 соседям, краевые стены идут "лесенкой")
                Point2[] dirs = kind.onWall ? Geometry.d8 : Geometry.d4;
                mark[c] = true;
                queue.clear();
                queue.addLast(c);
                while(!queue.isEmpty()){
                    int cur = queue.removeFirst();
                    for(Point2 d : dirs){
                        int x = cur % w + d.x, y = cur / w + d.y;
                        if(!g.in(x, y)) continue;
                        int i = x + y * w;
                        if(mark[i] || !isBase[i] || !eligible(i, kind, edge, surf, rule.exclude, used)) continue;
                        if(Mathf.len(x - x0, y - y0) / r + (rough[i] - 0.5f) * 1.5f < 1f){
                            mark[i] = true;
                            got++;
                            queue.addLast(i);
                        }
                    }
                }
                placed += got;
                patches++;
            }

            for(int i = 0; i < n; i++){
                if(!mark[i]) continue;
                put(i, rule.ore, kind, used);
                //то же самое в симметричных копиях, если там подходит
                int c = orbit.get(i % w, i / w, cx, cy);
                for(int m = 1; m < c; m++){
                    int j = cx[m] + cy[m] * w;
                    if(eligible(j, kind, edge, surf, rule.exclude, used)) put(j, rule.ore, kind, used);
                }
            }
        }
    }

    void put(int i, Block res, OrePreset.Kind kind, boolean[] used){
        used[i] = true;
        switch(kind){
            case ore, wallOre -> g.ore[i] = res.id;
            case floor -> {
                g.floor[i] = res.id;
                //на жидкость руда не ложится
                if(res.asFloor().isLiquid) g.ore[i] = 0;
            }
            case wall -> g.block[i] = res.id;
        }
    }

    /** Тайл свободен и подходит правилу: пол без стены (руда / пятно пола) или краевая стена (руда в стене / стена). */
    boolean eligible(int i, OrePreset.Kind kind, boolean[] edge, IntSet surf, boolean exclude, boolean[] used){
        if(used[i] || forbidden(i)) return false;
        if(kind.onWall) return edge[i] && (kind != OrePreset.Kind.wallOre || g.ore[i] == 0) && allowed(surf, exclude, g.block[i]);
        Block f = content.block(g.floor[i]);
        return g.block[i] == 0 && !f.asFloor().isLiquid && !(f instanceof SteamVent) &&
            (kind != OrePreset.Kind.ore || g.ore[i] == 0) && allowed(surf, exclude, g.floor[i]);
    }

    /** Стены, рядом с которыми (по 4 соседям) есть проход. */
    boolean[] edgeWalls(){
        int w = g.w, h = g.h;
        boolean[] edge = new boolean[w * h];
        for(int y = 0; y < h; y++){
            for(int x = 0; x < w; x++){
                int i = x + y * w;
                if(g.block[i] == 0) continue;
                edge[i] = (x > 0 && g.block[i - 1] == 0) || (x < w - 1 && g.block[i + 1] == 0) ||
                    (y > 0 && g.block[i - w] == 0) || (y < h - 1 && g.block[i + w] == 0);
            }
        }
        return edge;
    }

    /** Правила вулканов пресета: 3x3 на открытом сухом месте (на разрешённых полах), подальше от ядер; вид под пол; во всех копиях. */
    public void vents(OrePreset op, Rand rng){
        for(OrePreset.Rule rule : op.rules){
            if(rule.kind() != OrePreset.Kind.vent) continue;
            IntSet surf = new IntSet();
            for(Block s : rule.surfaces) surf.add(s.id);
            int count = Math.round(rng.random(Math.min(rule.amount, rule.amountTo), Math.max(rule.amount, rule.amountTo)));
            placeVents(count, surf, rule.exclude, rng);
        }
    }

    void placeVents(int count, IntSet surf, boolean exclude, Rand rng){
        Seq<SteamVent> types = content.blocks().select(bl -> bl instanceof SteamVent sv && sv.parent instanceof Floor).as();
        if(types.isEmpty() || count <= 0) return;
        int placed = 0;
        for(int attempt = 0; attempt < count * 300 && placed < count; attempt++){
            int vx = rng.random(3, g.w - 4), vy = rng.random(3, g.h - 4);
            if((area != null && !area[vx + vy * g.w]) || !ventSpot(vx, vy, surf, exclude)) continue;
            int c = orbit.get(vx, vy, cx, cy);
            //копии не налезают друг на друга у оси симметрии и тоже стоят на подходящем месте
            boolean ok = true;
            for(int k = 1; k < c && ok; k++){
                ok = Math.max(Math.abs(cx[k] - vx), Math.abs(cy[k] - vy)) >= 5 && ventSpot(cx[k], cy[k], surf, exclude);
            }
            if(!ok) continue;
            Floor under = (Floor)content.block(g.floor[vx + vy * g.w]);
            SteamVent vent = types.min(v -> v.parent == under ? -1f : colorDst(v.parent.mapColor, under.mapColor));
            for(int k = 0; k < c; k++){
                for(int dy = -1; dy <= 1; dy++){
                    for(int dx = -1; dx <= 1; dx++){
                        int i = (cx[k] + dx) + (cy[k] + dy) * g.w;
                        g.floor[i] = vent.id;
                        g.ore[i] = 0;
                    }
                }
            }
            placed++;
        }
    }

    /** Блок подходит под список поверхностей: пустой - любые, иначе "только на" или "кроме" (exclude). */
    static boolean allowed(IntSet surf, boolean exclude, int id){
        return surf.isEmpty() || surf.contains(id) != exclude;
    }

    /** 5x5 вокруг без стен, жидкостей, дорог/построек и других вулканов, сам вулкан 3x3 на разрешённых полах, дальше 16 тайлов от ядер. */
    boolean ventSpot(int vx, int vy, IntSet surf, boolean exclude){
        for(GenMap.CoreSpot core : g.cores){
            if(Mathf.dst(core.x, core.y, vx, vy) < 16) return false;
        }
        for(int dy = -2; dy <= 2; dy++){
            for(int dx = -2; dx <= 2; dx++){
                int x = vx + dx, y = vy + dy;
                if(!g.in(x, y)) return false;
                int i = x + y * g.w;
                Block f = content.block(g.floor[i]);
                if(g.block[i] != 0 || forbidden(i) || f instanceof SteamVent || f.asFloor().isLiquid || g.ore[i] == Blocks.spawn.id) return false;
                if(Math.abs(dx) <= 1 && Math.abs(dy) <= 1 && !allowed(surf, exclude, f.id)) return false;
            }
        }
        return true;
    }

    static float colorDst(Color a, Color b){
        return Math.abs(a.r - b.r) + Math.abs(a.g - b.g) + Math.abs(a.b - b.b);
    }
}
