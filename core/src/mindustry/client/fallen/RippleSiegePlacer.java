package mindustry.client.fallen;

import arc.*;
import arc.graphics.g2d.*;
import arc.input.*;
import arc.math.*;
import arc.math.geom.*;
import arc.scene.*;
import arc.scene.event.*;
import arc.scene.style.*;
import arc.struct.*;
import arc.util.*;
import mindustry.content.*;
import mindustry.core.*;
import mindustry.entities.bullet.*;
import mindustry.entities.units.*;
import mindustry.game.EventType.*;
import mindustry.game.*;
import mindustry.gen.*;
import mindustry.graphics.*;
import mindustry.ui.*;
import mindustry.ui.dialogs.*;
import mindustry.world.*;
import mindustry.world.blocks.defense.turrets.*;

import static mindustry.Vars.*;

/**
 * Осадная дуга турелей (по умолчанию рябей, другую выбираем по ПКМ на кнопке): выделяем рамкой место у вражеской базы,
 * и по краю зоны обстрела вражеских турелей встают турели впритык друг к другу, а с внешней стороны - линия подачи вдоль их контура:
 * по прямой перекрёстки, на поворотах избыточные затворы. Больше двух затворов подряд нельзя -
 * третий не примет предмет от второго (затвор не отдаёт затвору, если сам получил от затвора).
 */
public class RippleSiegePlacer{
    /** Запас от края зоны обстрела, мировые единицы. */
    private static final float margin = 2f;
    /** Ширина полосы у края зоны, в которой ищем места под турели. */
    private static final float band = tilesize * 1.5f;
    private static final int maxTurrets = 40, maxPathSteps = 1000;

    private static class Enemy{
        final float x, y, range, half;
        /** Бьёт по наземным постройкам - его зону надо обходить. */
        final boolean danger;

        Enemy(Building b, boolean danger){
            x = b.x;
            y = b.y;
            range = ((BaseTurret.BaseTurretBuild)b).range();
            half = b.hitSize() / 2f;
            this.danger = danger;
        }
    }

    /** Место под риппл: центральный тайл, запас до края зоны и положение вдоль дуги. */
    private static class Spot{
        final int x, y;
        final float clear;
        float p;

        Spot(int x, int y, float clear){
            this.x = x;
            this.y = y;
            this.clear = clear;
        }
    }

    /** Линия подачи по порядку и блок для каждого тайла. */
    private static class Line{
        final IntSeq tiles = new IntSeq();
        boolean[] gate;
    }

    private static final Seq<Enemy> enemies = new Seq<>();
    private static @Nullable Selector selector;

    static{
        Events.run(Trigger.draw, () -> {
            if(selector != null) selector.drawSelection();
        });
    }

    /** Выбранная турель: только на предметах (линия подачи несёт предметы) и бьющая по земле. */
    static ItemTurret turret(){
        Block b = content.block(Core.settings.getString("ripplesiege-turret", Blocks.ripple.name));
        return b instanceof ItemTurret t && usable(t) ? t : (ItemTurret)Blocks.ripple;
    }

    private static boolean usable(ItemTurret t){
        return t.targetGround && t.isPlaceable() && t.unlockedNow() && t.environmentBuildable();
    }

    /**
     * Дальность ручного выстрела: снаряд летит дальше радиуса автонаведения. Артиллерия (scaleLife) долетает
     * до range() от кончика ствола, остальные летят весь lifetime. Сплэш добиваем наполовину - на краю он слабый.
     * Берём лучший патрон, иначе риппл против риппла не встанет никогда: радиусы равны.
     */
    static float reach(ItemTurret t){
        float best = t.range;
        for(BulletType b : t.ammoTypes.values()){
            float flight = b.scaleLife ? t.range + b.rangeChange : Math.max(b.range, Mathf.zero(b.drag) ? b.speed * b.lifetime : 0f);
            best = Math.max(best, flight + t.shootY + b.splashDamageRadius / 2f);
        }
        return best;
    }

    public static void showSettings(){
        BaseDialog dialog = new BaseDialog(arc.Core.bundle.get("gl.fd.siege.title"));
        dialog.addCloseButton();
        dialog.cont.pane(p -> {
            int i = 0;
            for(Block b : content.blocks()){
                if(!(b instanceof ItemTurret t) || !usable(t)) continue;
                p.button(new TextureRegionDrawable(t.uiIcon), Styles.clearNoneTogglei, 40f, () -> Core.settings.put("ripplesiege-turret", t.name)).size(64f).checked(btn -> turret() == t)
                .tooltip(t.localizedName + "\n" + arc.Core.bundle.format("gl.fd.siege.range", Strings.autoFixed(t.range / tilesize, 1), Strings.autoFixed(reach(t) / tilesize, 1)));
                if(++i % 6 == 0) p.row();
            }
        }).row();
        dialog.cont.label(() -> arc.Core.bundle.format("gl.fd.siege.offset", (offset() > 0 ? "+" : "") + offset())).padTop(10).row();
        dialog.cont.slider(-10, 10, 1, offset(), v -> Core.settings.put("ripplesiege-offset", (int)v)).width(300f);
        dialog.show();
    }

    /** Сдвиг дуги от края зоны обстрела в тайлах: плюс - дальше от врага, минус - ближе (внутрь зоны). */
    private static int offset(){
        return Core.settings.getInt("ripplesiege-offset", 0);
    }

    /** Минимальный запас от края зоны с учётом сдвига, мировые единицы. */
    private static float minClear(){
        return margin + offset() * tilesize;
    }

    public static void start(){
        if(selector != null) selector.remove();
        selector = new Selector();
        Core.scene.add(selector);
        ui.showInfoFade(arc.Core.bundle.format("gl.fd.siege.select", turret().localizedName));
    }

    static void place(int x1, int y1, int x2, int y2){
        Unit unit = player.unit();
        if(unit == null || !unit.canBuild()){
            ui.showInfoFade(arc.Core.bundle.get("gl.fd.needbuilder"));
            return;
        }

        ItemTurret ripple = turret();
        int minX = Math.min(x1, x2), maxX = Math.max(x1, x2), minY = Math.min(y1, y2), maxY = Math.max(y1, y2);
        float rippleRange = reach(ripple), half = ripple.size * tilesize / 2f;

        collectEnemies(minX, minY, maxX, maxY, rippleRange);
        if(!enemies.contains(e -> e.danger)){
            ui.showInfoFade(arc.Core.bundle.get("gl.fd.siege.noturrets"));
            return;
        }

        //места у самого края зоны, откуда риппл достаёт хоть до одной вражеской турели
        Seq<Spot> spots = new Seq<>();
        Vec2 normal = new Vec2();
        for(int x = minX; x <= maxX; x++){
            for(int y = minY; y <= maxY; y++){
                float wx = x * tilesize + ripple.offset, wy = y * tilesize + ripple.offset;
                float clear = clearance(wx, wy, half);
                if(clear < minClear() || clear > minClear() + band) continue;
                if(!enemies.contains(e -> Mathf.dst(wx, wy, e.x, e.y) - e.half < rippleRange)) continue;
                if(!Build.validPlace(ripple, player.team(), x, y, 0)) continue;

                spots.add(new Spot(x, y, clear));
                Enemy e = limiting(wx, wy);
                normal.add(Tmp.v1.set(wx - e.x, wy - e.y).nor());
            }
        }
        if(spots.isEmpty()){
            ui.showInfoFade(arc.Core.bundle.format("gl.fd.siege.noplace", ripple.localizedName));
            return;
        }

        //идём вдоль дуги против часовой, тогда турели слева, а линия подачи справа - снаружи
        Vec2 tangent = new Vec2(-normal.y, normal.x);
        for(Spot s : spots) s.p = tangent.dot(s.x, s.y);
        spots.sort(s -> s.p);

        Seq<Spot> chain = new Seq<>();
        Line line = null;
        for(Spot first : spots){
            chain.add(first);
            line = buildLine(chain, ripple);
            if(line != null) break;
            chain.clear();
        }
        if(line == null){
            ui.showInfoFade(arc.Core.bundle.get("gl.fd.siege.noline"));
            return;
        }

        while(chain.size < maxTurrets){
            Spot last = chain.peek();
            Seq<Spot> next = spots.select(s -> s.p > last.p && touches(last, s, ripple.size)
                && !chain.contains(o -> Math.max(Math.abs(o.x - s.x), Math.abs(o.y - s.y)) < ripple.size));
            next.sort(s -> s.clear);

            Line found = null;
            for(Spot s : next){
                chain.add(s);
                found = buildLine(chain, ripple);
                if(found != null) break;
                chain.pop();
            }
            if(found == null) break;
            line = found;
        }

        //турель ставим перед первым тайлом линии рядом с ней, чтобы подача шла вслед за стройкой
        boolean[] placed = new boolean[chain.size];
        for(int i = 0; i < line.tiles.size; i++){
            int pos = line.tiles.get(i);
            for(int t = 0; t < chain.size; t++){
                if(!placed[t] && adjacent(chain.get(t), Point2.x(pos), Point2.y(pos), ripple)){
                    placed[t] = true;
                    unit.addBuild(new BuildPlan(chain.get(t).x, chain.get(t).y, 0, ripple));
                }
            }
            unit.addBuild(new BuildPlan(Point2.x(pos), Point2.y(pos), 0, line.gate[i] ? Blocks.overflowGate : Blocks.junction));
        }
        for(int t = 0; t < chain.size; t++){
            if(!placed[t]) unit.addBuild(new BuildPlan(chain.get(t).x, chain.get(t).y, 0, ripple));
        }

        ui.showInfoFade(ripple.localizedName + ": " + chain.size + ", " + arc.Core.bundle.format("gl.fd.siege.done", line.tiles.size));
    }

    private static void collectEnemies(int minX, int minY, int maxX, int maxY, float rippleRange){
        enemies.clear();
        float rx1 = minX * tilesize, ry1 = minY * tilesize, rx2 = maxX * tilesize, ry2 = maxY * tilesize;
        for(Building b : Groups.build){
            if(b.team == player.team() || b.team == Team.derelict || !(b.block instanceof Turret t)) continue;
            Enemy e = new Enemy(b, t.targetGround && t.targetBlocks);
            float dst = Mathf.dst(b.x, b.y, Mathf.clamp(b.x, rx1, rx2), Mathf.clamp(b.y, ry1, ry2));
            if(dst < Math.max(e.range, rippleRange) + tilesize * 8) enemies.add(e);
        }
    }

    /** Насколько точка с постройкой радиуса half дальше края ближайшей зоны обстрела (как в BlockIndexer.findTile). */
    private static float clearance(float x, float y, float half){
        float min = Float.MAX_VALUE;
        for(Enemy e : enemies){
            if(e.danger) min = Math.min(min, Mathf.dst(x, y, e.x, e.y) - e.range - half);
        }
        return min;
    }

    private static Enemy limiting(float x, float y){
        return enemies.min(e -> e.danger, e -> Mathf.dst(x, y, e.x, e.y) - e.range);
    }

    private static boolean touches(Spot a, Spot b, int size){
        return Math.max(Math.abs(a.x - b.x), Math.abs(a.y - b.y)) == size;
    }

    /** Тайл (x, y) примыкает стороной к турели. */
    private static boolean adjacent(Spot s, int x, int y, Block block){
        int lx = x - (s.x + block.sizeOffset), ly = y - (s.y + block.sizeOffset), n = block.size;
        return (lx >= 0 && lx < n && (ly == -1 || ly == n)) || (ly >= 0 && ly < n && (lx == -1 || lx == n));
    }

    /**
     * Линия подачи по внешнему контуру цепочки: обход по правилу левой руки (турели слева)
     * от самого дальнего от врага тайла у первой турели до такого же у последней.
     * null - если линию так не проложить.
     */
    private static @Nullable Line buildLine(Seq<Spot> chain, Block block){
        int n = block.size, off = block.sizeOffset;
        IntSet occ = new IntSet();
        for(Spot s : chain){
            for(int i = 0; i < n; i++){
                for(int j = 0; j < n; j++) occ.add(Point2.pack(s.x + off + i, s.y + off + j));
            }
        }

        int[] start = outerTile(chain.first(), block, occ), end = outerTile(chain.peek(), block, occ);
        if(start == null || end == null) return null;

        Line line = new Line();
        IntSet visited = new IntSet();
        int x = start[0], y = start[1], h = (start[2] + 1) % 4;
        line.tiles.add(Point2.pack(x, y));
        visited.add(Point2.pack(x, y));
        for(int steps = 0; x != end[0] || y != end[1]; steps++){
            if(steps > maxPathSteps) return null;
            int l = (h + 1) % 4;
            if(!occ.contains(Point2.pack(x + Geometry.d4x(l), y + Geometry.d4y(l)))){
                h = l;
            }else if(occ.contains(Point2.pack(x + Geometry.d4x(h), y + Geometry.d4y(h)))){
                h = (h + 3) % 4;
                continue;
            }
            x += Geometry.d4x(h);
            y += Geometry.d4y(h);
            if(!visited.add(Point2.pack(x, y))) return null;
            line.tiles.add(Point2.pack(x, y));
        }

        //на поворотах затворы, по прямой перекрёстки
        int size = line.tiles.size;
        line.gate = new boolean[size];
        for(int i = 1; i < size - 1; i++){
            line.gate[i] = dir(line.tiles.get(i - 1), line.tiles.get(i)) != dir(line.tiles.get(i), line.tiles.get(i + 1));
        }
        if(!gatesOk(line.gate)) return null;

        //каждой турели нужен соседний затвор - перекрёсток в неё не отдаёт
        for(Spot s : chain){
            int fallback = -1;
            boolean fed = false;
            for(int i = 0; i < size && !fed; i++){
                if(!adjacent(s, Point2.x(line.tiles.get(i)), Point2.y(line.tiles.get(i)), block)) continue;
                if(line.gate[i]){
                    fed = true;
                }else if(fallback == -1){
                    line.gate[i] = true;
                    if(gatesOk(line.gate)) fallback = i;
                    line.gate[i] = false;
                }
            }
            if(fed) continue;
            if(fallback == -1) return null;
            line.gate[fallback] = true;
        }

        IntIntMap index = new IntIntMap();
        for(int i = 0; i < size; i++) index.put(line.tiles.get(i), i);
        for(int i = 0; i < size; i++){
            int pos = line.tiles.get(i), px = Point2.x(pos), py = Point2.y(pos);
            if(!Build.validPlace(Blocks.junction, player.team(), px, py, 0)) return null;
            if(clearance(px * tilesize, py * tilesize, tilesize / 2f) < minClear()) return null;
            //соседи по линии - только предыдущий и следующий, иначе предметы утекут вбок
            for(int d = 0; d < 4; d++){
                int j = index.get(Point2.pack(px + Geometry.d4x(d), py + Geometry.d4y(d)), -1);
                if(j != -1 && Math.abs(j - i) != 1) return null;
            }
        }
        return line;
    }

    /** Свободный тайл у стороны турели, дальше всех от врага: {x, y, сторона турели}. */
    private static int[] outerTile(Spot s, Block block, IntSet occ){
        int n = block.size, bx = s.x + block.sizeOffset, by = s.y + block.sizeOffset;
        int[] best = null;
        float bestClear = -Float.MAX_VALUE;
        for(int side = 0; side < 4; side++){
            for(int k = 0; k < n; k++){
                int x = switch(side){
                    case 0 -> bx + n;
                    case 2 -> bx - 1;
                    default -> bx + k;
                };
                int y = switch(side){
                    case 1 -> by + n;
                    case 3 -> by - 1;
                    default -> by + k;
                };
                if(occ.contains(Point2.pack(x, y))) continue;
                float clear = clearance(x * tilesize, y * tilesize, 0f);
                if(clear > bestClear){
                    bestClear = clear;
                    best = new int[]{x, y, side};
                }
            }
        }
        return best;
    }

    private static int dir(int from, int to){
        return Tile.relativeTo(Point2.x(from), Point2.y(from), Point2.x(to), Point2.y(to));
    }

    private static boolean gatesOk(boolean[] gate){
        int run = 0;
        for(boolean g : gate){
            run = g ? run + 1 : 0;
            if(run > 2) return false;
        }
        return true;
    }

    /** Прозрачный слой поверх экрана: ЛКМ тянем рамку, ПКМ - отмена. Камера работает как обычно. */
    private static class Selector extends Element{
        private final Vec2 start = new Vec2(), end = new Vec2();
        private boolean dragging;

        Selector(){
            setFillParent(true);

            addListener(new InputListener(){
                @Override
                public boolean touchDown(InputEvent event, float x, float y, int pointer, KeyCode button){
                    if(button == KeyCode.mouseRight){
                        //удаляться прямо в touchDown нельзя - сцена следом добавляет touch focus (NPE)
                        dragging = false;
                        Core.app.post(Selector.this::close);
                        return true;
                    }
                    start.set(Core.input.mouseWorld());
                    end.set(start);
                    dragging = true;
                    return true;
                }

                @Override
                public void touchDragged(InputEvent event, float x, float y, int pointer){
                    end.set(Core.input.mouseWorld());
                }

                @Override
                public void touchUp(InputEvent event, float x, float y, int pointer, KeyCode button){
                    if(!dragging) return;
                    end.set(Core.input.mouseWorld());
                    close();
                    place(World.toTile(start.x), World.toTile(start.y), World.toTile(end.x), World.toTile(end.y));
                }
            });
        }

        void close(){
            remove();
            if(selector == this) selector = null;
        }

        void drawSelection(){
            if(!dragging) return;
            float x1 = World.toTile(Math.min(start.x, end.x)) * tilesize - tilesize / 2f, y1 = World.toTile(Math.min(start.y, end.y)) * tilesize - tilesize / 2f;
            float x2 = World.toTile(Math.max(start.x, end.x)) * tilesize + tilesize / 2f, y2 = World.toTile(Math.max(start.y, end.y)) * tilesize + tilesize / 2f;
            Draw.z(Layer.overlayUI);
            Lines.stroke(1f, Pal.accent);
            Lines.rect(x1, y1, x2 - x1, y2 - y1);
            Draw.reset();
        }
    }
}
