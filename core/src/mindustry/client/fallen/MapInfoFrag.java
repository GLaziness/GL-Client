package mindustry.client.fallen;

import arc.*;
import arc.func.*;
import arc.graphics.*;
import arc.input.KeyCode;
import arc.math.*;
import arc.math.geom.*;
import arc.scene.*;
import arc.scene.event.*;
import arc.scene.ui.*;
import arc.scene.ui.layout.*;
import arc.struct.*;
import arc.util.*;
import mindustry.content.Blocks;
import mindustry.core.UI;
import mindustry.ctype.UnlockableContent;
import mindustry.game.EventType.*;
import mindustry.game.*;
import mindustry.game.Teams.*;
import mindustry.gen.*;
import mindustry.ui.*;
import mindustry.world.*;
import mindustry.type.*;
import mindustry.client.Spectate;

import static arc.Core.graphics;
import static mindustry.Vars.*;

public class MapInfoFrag extends Table {
    private static final int iconCols = 6;

    private boolean visible = false;
    private float lastX = 0, lastY = 0;
    private boolean centered = false;
    /** Значения правил по умолчанию — всё, что от них отличается, подсвечивается белым. */
    private Rules defaultRules;

    private ObjectMap<Item, IntSeq> orePositions = new ObjectMap<>();
    private ObjectMap<Block, IntSeq> floorPositions = new ObjectMap<>();
    private ObjectMap<Block, IntSeq> wallPositions = new ObjectMap<>();
    private ObjectIntMap<String> cycleIndices = new ObjectIntMap<>();
    /** Кластеры считаются лениво при первом Shift-клике и сбрасываются при пересканировании. */
    private ObjectMap<String, Seq<Cluster>> clusterCache = new ObjectMap<>();
    /** Команды, у которых раскрыт список блоков. */
    private ObjectSet<Team> expandedTeams = new ObjectSet<>();

    private Table resTable = new Table();
    private Table floorTable = new Table();
    private Table teamTable = new Table();
    private Table teamBlocksTable = new Table();
    private Table wallTable = new Table();
    private Table bannedTable = new Table();

    public void build(Group parent) {
        parent.addChild(this);
        defaultRules = new Rules();

        float w = Core.settings.getFloat("mapfragwidth", 500f);
        float h = Core.settings.getFloat("mapfragheigh", 700f);
        if(w < 50f) w = 500f;
        if(h < 50f) h = 700f;
        setSize(w, h);

        this.touchable = Touchable.childrenOnly;
        visible(() -> ui.hudfrag.shown && visible && state.isGame());

        table(Styles.black6, main -> {
            // ВЕРХНЯЯ ПАНЕЛЬ
            main.table(hp -> {
                ImageButton drag = hp.button(Icon.move, Styles.cleari, () -> {}).size(35f).get();
                drag.addListener(new InputListener() {
                    @Override
                    public boolean touchDown(InputEvent event, float x, float y, int pointer, KeyCode button) {
                        lastX = x; lastY = y; return true;
                    }
                    @Override
                    public void touchDragged(InputEvent event, float x, float y, int pointer) {
                        moveBy(x - lastX, y - lastY);
                    }

                    @Override
                    public void touchUp(InputEvent event, float x, float y, int pointer, KeyCode button) {
                        Core.settings.put("mapfrag-x", MapInfoFrag.this.x);
                        Core.settings.put("mapfrag-y", MapInfoFrag.this.y);
                    }
                });

                hp.add(arc.Core.bundle.get("gl.ui.mapinfo.1")).padLeft(10).growX().left();
                hp.button(Icon.refresh, Styles.cleari, this::scanWorld).size(35f);
                hp.button(Icon.edit, Styles.cleari, () -> ui.mapInfoDial.show()).size(35f);
                hp.button(Icon.cancel, Styles.cleari, this::toggle).size(35f);
            }).growX().pad(4);

            main.row();

            main.pane(p -> {
                p.top().defaults().growX().pad(4);

                // 1. Attributes & Multipliers (две колонки)
                p.table(top -> {
                    top.defaults().growX().top();

                    top.table(Styles.black3, t -> {
                        t.add(arc.Core.bundle.get("gl.ui.mapinfo.2")).colspan(2).padBottom(4).row();
                        t.add("Size:").left().color(Color.lightGray).fontScale(0.8f);
                        t.label(() -> world.width() + "x" + world.height()).right().padLeft(10).fontScale(0.8f).row();
                        addProp(t, "Waves:", r -> r.waves, this::yesNo);
                        addProp(t, "Win Wave:", r -> r.winWave, v -> v > 0 ? "" + v : "Inf");
                        addProp(t, "Initial Sp:", r -> r.initialWaveSpacing, v -> Strings.autoFixed(v / 60f, 1) + "s");
                        addProp(t, "Wave Sp:", r -> r.waveSpacing, v -> Strings.autoFixed(v / 60f, 1) + "s");
                        addProp(t, "Solar Power:", r -> r.solarMultiplier, this::mul);
                        addProp(t, "Unit Cap Var:", r -> r.unitCapVariable, this::yesNo);
                    }).pad(2);

                    // GL: a phone window is too narrow for two columns, the right one was cut off
                    if(mobile) top.row();

                    top.table(Styles.black3, t -> {
                        t.add(arc.Core.bundle.get("gl.ui.mapinfo.3")).colspan(2).padBottom(4).row();
                        addProp(t, "Build Cost:", r -> r.buildCostMultiplier, this::mul);
                        addProp(t, "Build Spd:", r -> r.buildSpeedMultiplier, this::mul);
                        addProp(t, "Block HP:", r -> r.blockHealthMultiplier, this::mul);
                        addProp(t, "Unit HP:", r -> r.unitHealthMultiplier, this::mul);
                        addProp(t, "Unit Dmg:", r -> r.unitDamageMultiplier, this::mul);
                        addProp(t, "Unit Cost:", r -> r.unitCostMultiplier, this::mul);
                        addProp(t, "Base Unit Cap:", r -> r.unitCap, v -> "" + v);
                    }).pad(2);
                }).row();

                // 2. Rules (булевые, две колонки)
                p.table(Styles.black3, t -> {
                    t.add(arc.Core.bundle.get("gl.ui.mapinfo.4")).colspan(2).padBottom(4).row();
                    t.defaults().growX().left().uniformX();

                    addBoolProp(t, "map_inf.fire", r -> r.fire);
                    addBoolProp(t, "map_inf.dExplosions", r -> r.damageExplosions);
                    t.row();
                    addBoolProp(t, "map_inf.rExplosions", r -> r.reactorExplosions);
                    addBoolProp(t, "map_inf.luBuild", r -> r.logicUnitBuild);
                    t.row();
                    addBoolProp(t, "map_inf.sAllowed", r -> r.schematicsAllowed);
                    addBoolProp(t, "map_inf.cCapture", r -> r.coreCapture);
                    t.row();
                    addBoolProp(t, "map_inf.fogWar", r -> r.fog);
                    addBoolProp(t, "map_inf.coreInc", r -> r.coreIncinerates);
                    t.row();
                    addBoolProp(t, "map_inf.oDCore", r -> r.onlyDepositCore);
                    addBoolProp(t, "map_inf.randWave", r -> r.randomWaveAI);
                    t.row();
                    addBoolProp(t, "map_inf.airSpawns", r -> r.airUseSpawns);
                }).row();

                addCopySection(p, arc.Core.bundle.get("gl.ui.mapinfo.5"), resTable, () -> copySection("Resources", orePositions));
                addCopySection(p, arc.Core.bundle.get("gl.ui.mapinfo.6"), floorTable, () -> copySection("Floors", floorPositions));
                addCopySection(p, arc.Core.bundle.get("gl.ui.mapinfo.7"), wallTable, () -> copySection("Walls", wallPositions));

                p.table(Styles.black3, teams -> {
                    teams.add(arc.Core.bundle.get("gl.ui.mapinfo.8")).pad(4).row();
                    teams.add(teamTable).growX();
                }).row();

                p.table(Styles.black3, blocks -> {
                    blocks.add(arc.Core.bundle.get("gl.ui.mapinfo.18")).pad(4).row();
                    blocks.add(teamBlocksTable).growX();
                }).row();

                p.table(Styles.black3, banned -> {
                    banned.add(arc.Core.bundle.get("gl.ui.mapinfo.9")).pad(4).row();
                    banned.add(bannedTable).growX();
                }).row();

            }).grow().scrollX(false).update(HoverScroll::update);

        }).grow();

        // Позиционирование
        update(() -> {
            if(!centered && graphics.getWidth() > 0){
                if(Core.settings.has("mapfrag-x") && Core.settings.has("mapfrag-y")){
                    float sx = Core.settings.getFloat("mapfrag-x");
                    float sy = Core.settings.getFloat("mapfrag-y");

                    sx = Mathf.clamp(sx, 0, Core.graphics.getWidth() - width);
                    sy = Mathf.clamp(sy, 0, Core.graphics.getHeight() - height);
                    setPosition(sx, sy);
                } else {
                    setPosition(graphics.getWidth() / 2f, graphics.getHeight() / 2f, Align.center);
                }

                centered = true;
            }
        });

        Events.on(WorldLoadEvent.class, e -> {
            cycleIndices.clear();
            expandedTeams.clear();
            scanWorld();
        });
    }

    private void addCopySection(Table p, String title, Table content, Runnable copy) {
        p.table(Styles.black3, t -> {
            t.button(b -> b.add("[accent]" + title + "[]").fontScale(0.8f), Styles.cleart, copy)
                .growX().pad(4).tooltip(arc.Core.bundle.get("gl.ui.mapinfo.19")).row();
            t.add(content).growX();
        }).row();
    }

    /** Строка свойства: серым — значение по умолчанию, белым — изменённое. */
    private <T> void addProp(Table t, String name, Func<Rules, T> get, Func<T, String> format) {
        t.add(name).left().color(Color.lightGray).fontScale(0.8f);
        t.label(() -> {
            T current = get.get(state.rules);
            boolean isDefault = Structs.eq(current, get.get(defaultRules));
            return (isDefault ? "[gray]" : "[white]") + format.get(current);
        }).right().padLeft(10).fontScale(0.8f).row();
    }

    private void addBoolProp(Table t, String key, Boolf<Rules> get) {
        String name = Core.bundle.get(key);
        t.label(() -> {
            boolean current = get.get(state.rules);
            String icon = current ? "[green]" + Iconc.ok : "[scarlet]" + Iconc.cancel;
            String color = current == get.get(defaultRules) ? "[gray]" : "[white]";
            return icon + " " + color + name;
        }).fontScale(0.8f).padRight(10).wrap().growX(); // GL: long names used to run past the window on a phone
    }

    private String yesNo(boolean v) {
        return v ? "Yes" : "No";
    }

    private String mul(float v) {
        return Strings.autoFixed(v, 2) + "x";
    }

    private void scanWorld() {
        if(world == null || world.tiles == null) return;

        Threads.daemon(() -> {
            ObjectMap<Item, IntSeq> tmpOres = new ObjectMap<>();
            ObjectMap<Block, IntSeq> tmpFloors = new ObjectMap<>();
            ObjectMap<Block, IntSeq> tmpWalls = new ObjectMap<>();

            for(Tile tile : world.tiles){
                // 1. Ресурсы
                Item drop = tile.drop();
                if(drop != null){
                    tmpOres.get(drop, IntSeq::new).add(tile.pos());
                }

                // 2. Стены
                Block b = tile.block();
                if(b != Blocks.air && b.isStatic()){
                    tmpWalls.get(b, IntSeq::new).add(tile.pos());
                }

                // 3. Полы
                Block floor = tile.floor();
                if(floor != null && floor != Blocks.air){
                    tmpFloors.get(floor, IntSeq::new).add(tile.pos());
                }
            }

            Core.app.post(() -> {
                orePositions = tmpOres;
                floorPositions = tmpFloors;
                wallPositions = tmpWalls;
                rebuildDynamicContent();
            });
        });
    }

    private void rebuildDynamicContent() {
        resTable.clear();
        floorTable.clear();
        wallTable.clear();
        teamTable.clear();
        teamBlocksTable.clear();
        bannedTable.clear();
        clusterCache.clear();

        fillIconButtonTable(resTable, orePositions, "ore:");
        fillIconButtonTable(floorTable, floorPositions, "floor:");
        fillIconButtonTable(wallTable, wallPositions, "wall:");

        buildTeamSection();
        buildTeamBlocksSection();
        buildBannedSection();
    }

    private void buildTeamSection() {
        class View {
            boolean bh, bd, bs, us, uc, uh, ud, ucr, ir;
        }
        View v = new View();

        // state.teams.present вместо Team.all: team.data() создаёт TeamData для каждой из 256 команд
        Seq<TeamData> activeTeams = state.teams.present.select(d -> !d.cores.isEmpty() || d.unitCount > 0);

        if(activeTeams.isEmpty()){
            teamTable.add(arc.Core.bundle.get("gl.ui.mapinfo.20")).color(Color.gray).fontScale(0.8f);
            return;
        }

        for(TeamData data : activeTeams){
            Rules.TeamRule tr = state.rules.teams.get(data.team);
            if(tr.blockHealthMultiplier != 1f) v.bh = true;
            if(tr.blockDamageMultiplier != 1f) v.bd = true;
            if(tr.buildSpeedMultiplier != 1f) v.bs = true;
            if(tr.unitBuildSpeedMultiplier != 1f) v.us = true;
            if(tr.unitCostMultiplier != 1f) v.uc = true;
            if(tr.unitHealthMultiplier != 1f) v.uh = true;
            if(tr.unitDamageMultiplier != 1f) v.ud = true;
            if(tr.unitCrashDamageMultiplier != 1f) v.ucr = true;
            if(state.rules.infiniteResources || tr.infiniteResources) v.ir = true;
        }

        // Одна сетка на заголовок и строки, чтобы колонки совпадали
        Table t = teamTable;
        t.defaults().pad(1, 3, 1, 3).center();

        t.add(arc.Core.bundle.get("gl.ui.mapinfo.10")).left().growX().fontScale(0.8f);
        if(v.bh) header(t, "BHp");
        if(v.bd) header(t, "BDmg");
        if(v.bs) header(t, "BSpd");
        if(v.us) header(t, "USpd");
        if(v.uc) header(t, "UCost");
        if(v.uh) header(t, "UHp");
        if(v.ud) header(t, "UDmg");
        if(v.ucr) header(t, "UCrash");
        header(t, "" + Iconc.home);
        header(t, "" + Iconc.units);
        header(t, "" + Iconc.blockDuo);
        if(v.ir) header(t, "InfRes");
        t.row();

        for(TeamData data : activeTeams){
            Team team = data.team;
            Rules.TeamRule tr = state.rules.teams.get(team);

            t.add(team.coloredName()).left().growX().fontScale(0.85f).ellipsis(true);
            if(v.bh) cell(t, formatMul(tr.blockHealthMultiplier));
            if(v.bd) cell(t, formatMul(tr.blockDamageMultiplier));
            if(v.bs) cell(t, formatMul(tr.buildSpeedMultiplier));
            if(v.us) cell(t, formatMul(tr.unitBuildSpeedMultiplier));
            if(v.uc) cell(t, formatMul(tr.unitCostMultiplier));
            if(v.uh) cell(t, formatMul(tr.unitHealthMultiplier));
            if(v.ud) cell(t, formatMul(tr.unitDamageMultiplier));
            if(v.ucr) cell(t, formatMul(tr.unitCrashDamageMultiplier));
            cell(t, "" + data.cores.size);
            cell(t, "" + data.unitCount);
            cell(t, UI.formatAmount(data.buildings.size));
            if(v.ir){
                boolean ir = state.rules.infiniteResources || tr.infiniteResources;
                cell(t, ir ? "[green]" + Iconc.ok : "[gray]" + Iconc.cancel);
            }
            t.row();
        }
    }

    private void header(Table t, String text) {
        addVLine(t);
        t.add("[gray]" + text).fontScale(0.8f);
    }

    private void cell(Table t, String text) {
        addVLine(t);
        t.add(text).fontScale(0.85f);
    }

    /** Постройки каждой команды: раскрывающийся список иконок, клик — переход к следующему блоку этого типа. */
    private void buildTeamBlocksSection() {
        Seq<TeamData> teams = state.teams.present.select(d -> d.buildings.size > 0);

        if(teams.isEmpty()){
            teamBlocksTable.add(arc.Core.bundle.get("gl.ui.mapinfo.21")).color(Color.gray).fontScale(0.8f);
            return;
        }

        for(TeamData data : teams){
            Team team = data.team;

            ObjectMap<Block, IntSeq> blocks = new ObjectMap<>();
            for(Building build : data.buildings){
                blocks.get(build.block, IntSeq::new).add(build.tile.pos());
            }

            Table content = new Table();
            content.left();
            fillIconButtonTable(content, blocks, "team" + team.id + ":");

            Collapser coll = new Collapser(content, !expandedTeams.contains(team));

            teamBlocksTable.button(b -> {
                b.left();
                b.image(Icon.downOpen).size(14f).padRight(6).update(i ->
                    i.setDrawable(coll.isCollapsed() ? Icon.rightOpen : Icon.downOpen));
                b.add(team.coloredName()).fontScale(0.85f).growX().left();
                b.add("[lightgray]" + arc.Core.bundle.format("gl.ui.mapinfo.22", blocks.size, UI.formatAmount(data.buildings.size))).fontScale(0.8f);
            }, Styles.cleart, () -> {
                coll.toggle(false);
                if(coll.isCollapsed()) expandedTeams.remove(team);
                else expandedTeams.add(team);
            }).growX().height(28f).pad(1, 4, 1, 4).row();

            teamBlocksTable.add(coll).growX().row();
        }
    }

    private void addVLine(Table t) {
        t.image(Tex.whiteui).color(Color.gray).width(1f).fillY().pad(0);
    }

    private String formatMul(float val) {
        if (val == 1f) return "[gray]1";
        return (val > 1f ? "[green]" : "[scarlet]") + Strings.autoFixed(val, 2);
    }

    private void buildBannedSection() {
        bannedTable.top().left();

        if(!state.rules.bannedBlocks.isEmpty()){
            bannedTable.add(arc.Core.bundle.get("gl.ui.mapinfo.14") + " ").top().left().padRight(4);
            bannedTable.table(icons -> {
                icons.left();
                int i = 0;
                for(Block b : state.rules.bannedBlocks){
                    if(b == null) continue;
                    icons.image(b.uiIcon).size(20).pad(1).tooltip(b.localizedName);
                    if(++i % 12 == 0) icons.row();
                }
            }).left().growX().row();
        }

        if(!state.rules.bannedUnits.isEmpty()){
            float padTop = state.rules.bannedBlocks.isEmpty() ? 0 : 4f;
            bannedTable.add(arc.Core.bundle.get("gl.ui.mapinfo.15") + " ").top().left().padRight(4).padTop(padTop);
            bannedTable.table(icons -> {
                icons.left();
                int i = 0;
                for(UnitType u : state.rules.bannedUnits){
                    if(u == null) continue;
                    icons.image(u.uiIcon).size(20).pad(1).tooltip(u.localizedName);
                    if(++i % 12 == 0) icons.row();
                }
            }).left().growX().padTop(padTop).row();
        }

        if(state.rules.bannedBlocks.isEmpty() && state.rules.bannedUnits.isEmpty()){
            bannedTable.add(arc.Core.bundle.get("gl.ui.mapinfo.16")).color(Color.gray).fontScale(0.8f);
        }
    }

    private <T extends UnlockableContent> void fillIconButtonTable(Table table, ObjectMap<T, IntSeq> data, String keyPrefix) {
        Seq<T> keys = data.keys().toSeq();
        keys.sort(k -> -data.get(k).size);

        int count = 0;
        for(T content : keys){
            IntSeq posSeq = data.get(content);
            table.button(b -> {
                b.image(content.uiIcon).size(22);
                b.add(UI.formatAmount(posSeq.size)).fontScale(0.8f).padLeft(2);
            }, Styles.cleart, () -> {
                // многоблочные постройки хранят центр, поэтому соседи в кластере отстоят на size тайлов
                int step = content instanceof Block block ? block.size : 1;
                if(Core.input.shift()) cycleCluster(keyPrefix + content.name, posSeq, step);
                else cycle(keyPrefix + content.name, posSeq);
            }).pad(2).left().tooltip(content.localizedName + "\n[lightgray]" + arc.Core.bundle.get("gl.ui.mapinfo.23"));
            if(++count % iconCols == 0) table.row();
        }
    }

    private void cycle(String key, IntSeq positions) {
        if(positions == null || positions.size == 0) return;

        int index = cycleIndices.get(key, 0);
        int pos = positions.get(index % positions.size);

        Spectate.INSTANCE.spectate(new Vec2(Point2.x(pos) * tilesize, Point2.y(pos) * tilesize));
        cycleIndices.put(key, (index + 1) % positions.size);
    }

    /** Переход к следующему кластеру (связной группе) тайлов, от крупных к мелким. */
    private void cycleCluster(String key, IntSeq positions, int step) {
        if(positions == null || positions.size == 0) return;

        Seq<Cluster> clusters = clusterCache.get(key, () -> findClusters(positions, step));
        String indexKey = "cluster:" + key;
        int index = cycleIndices.get(indexKey, 0) % clusters.size;
        Cluster c = clusters.get(index);

        Spectate.INSTANCE.spectate(new Vec2(c.x * tilesize, c.y * tilesize));
        ui.showInfoFade("Cluster " + (index + 1) + "/" + clusters.size + " [lightgray](" + c.size + ")");
        cycleIndices.put(indexKey, (index + 1) % clusters.size);
    }

    private Seq<Cluster> findClusters(IntSeq positions, int step) {
        IntSet remaining = new IntSet(positions.size);
        for(int i = 0; i < positions.size; i++) remaining.add(positions.get(i));

        Seq<Cluster> clusters = new Seq<>();
        IntSeq queue = new IntSeq();

        for(int i = 0; i < positions.size; i++){
            int start = positions.get(i);
            if(!remaining.remove(start)) continue;

            queue.clear();
            queue.add(start);
            long sumX = 0, sumY = 0;

            // BFS по соседям в пределах step (включая диагонали)
            for(int q = 0; q < queue.size; q++){
                int pos = queue.get(q);
                int x = Point2.x(pos), y = Point2.y(pos);
                sumX += x;
                sumY += y;

                for(int dx = -step; dx <= step; dx++){
                    for(int dy = -step; dy <= step; dy++){
                        int other = Point2.pack(x + dx, y + dy);
                        if(remaining.remove(other)) queue.add(other);
                    }
                }
            }

            // центр масс; если он вне кластера (кольцо, дуга) — ближайший к нему тайл кластера
            float cx = (float)sumX / queue.size, cy = (float)sumY / queue.size;
            int best = queue.first();
            float bestDst = Float.MAX_VALUE;
            for(int q = 0; q < queue.size; q++){
                int pos = queue.get(q);
                float dst = Mathf.dst2(Point2.x(pos), Point2.y(pos), cx, cy);
                if(dst < bestDst){
                    bestDst = dst;
                    best = pos;
                }
            }

            clusters.add(new Cluster(Point2.x(best), Point2.y(best), queue.size));
        }

        clusters.sort(c -> -c.size);
        return clusters;
    }

    private static class Cluster {
        final int x, y, size;

        Cluster(int x, int y, int size) {
            this.x = x;
            this.y = y;
            this.size = size;
        }
    }

    public void toggle() {
        visible = !visible;
        if(visible) {
            toFront();
            fitToScreen();
            // постройки команд меняются постоянно, поэтому пересканируем при каждом открытии
            scanWorld();
        }
    }

    /** GL: the window is 500x700 by default, taller than a phone screen - it was simply cut off. */
    public void fitToScreen(){
        if(Core.scene == null) return;
        float maxW = Core.scene.getWidth() - 16f, maxH = Core.scene.getHeight() - 16f;
        setSize(Math.min(getWidth(), maxW), Math.min(getHeight(), maxH));
        setPosition(
            Mathf.clamp(x, 8f, Math.max(8f, Core.scene.getWidth() - getWidth() - 8f)),
            Mathf.clamp(y, 8f, Math.max(8f, Core.scene.getHeight() - getHeight() - 8f))
        );
    }

    public void resetPos(){
       setPosition(Core.graphics.getWidth() / 2f, 150f, Align.bottom);
    }

    public void updateSize(){
        float w = Core.settings.getFloat("mapfragwidth", 500f);
        float h = Core.settings.getFloat("mapfragheigh", 700f);
        if(w < 50f) w = 500f;
        if(h < 50f) h = 700f;
        setSize(w, h);
        fitToScreen();
    }

    private <T extends UnlockableContent> void copySection(String title, ObjectMap<T, IntSeq> data) {
        if (data.isEmpty()) {
            return;
        }

        StringBuilder sb = new StringBuilder();
        sb.append("[accent]-- ").append(title).append(" --[white]\n");

        Seq<T> keys = data.keys().toSeq();
        keys.sort(k -> -data.get(k).size);
        for (T content : keys) {
            sb.append(Fonts.getUnicodeStr(content.name))
                    .append("x")
                    .append(data.get(content).size)
                    .append("; ");
        }

        Core.app.setClipboardText(sb.toString());
        ui.showInfoFade("@copied");
    }
}
