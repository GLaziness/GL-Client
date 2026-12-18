package mindustry.client.fallen.mapgen;

import arc.*;
import arc.graphics.*;
import arc.graphics.g2d.*;
import arc.input.*;
import arc.math.*;
import arc.math.geom.*;
import arc.scene.*;
import arc.scene.event.*;
import arc.scene.ui.layout.*;
import arc.struct.*;
import arc.util.*;
import mindustry.client.fallen.mapgen.NoiseGen.*;
import mindustry.core.*;
import mindustry.game.EventType.*;
import mindustry.gen.*;
import mindustry.graphics.*;
import mindustry.ui.*;
import mindustry.world.*;
import mindustry.world.blocks.environment.*;

import static mindustry.Vars.*;

/**
 * Передвижное окно генератора руд поверх текущей карты: в редакторе карт и в "Редактировать в игре".
 * Кнопка сразу перегенерирует руды (в редакторе - одна операция Ctrl+Z), можно ограничить область и задать симметрию.
 */
public class OreGenFrag extends Table{
    public boolean open;
    final OreLayerGen gen = new OreLayerGen();
    final OreDialog oreDialog = new OreDialog();
    final Table body = new Table(), stats = new Table();
    final Selector selector = new Selector();
    /** область {x0, y0, x1, y1} включительно; null - вся карта */
    @Nullable int[] region;
    /** что выбрала автосимметрия для текущей карты (считается при перестроении окна) */
    Sym detected = Sym.none;
    boolean positioned;
    float lastX, lastY;

    public OreGenFrag(){
        background(Styles.black6);
        margin(6f);
        touchable = Touchable.enabled;
        GenStore.readFields(GenStore.section("oreWindow"), gen);

        table(top -> {
            top.add("@fdgen.ores.title").color(Pal.accent).growX().left().padRight(8f);
            Element drag = top.button(Icon.move, Styles.cleari, () -> {}).size(36f).get();
            drag.addListener(new InputListener(){
                @Override
                public boolean touchDown(InputEvent e, float x, float y, int p, KeyCode b){
                    lastX = e.stageX;
                    lastY = e.stageY;
                    return true;
                }

                @Override
                public void touchDragged(InputEvent e, float x, float y, int p){
                    moveBy(e.stageX - lastX, e.stageY - lastY);
                    keepInside();
                    lastX = e.stageX;
                    lastY = e.stageY;
                }

                @Override
                public void touchUp(InputEvent e, float x, float y, int p, KeyCode b){
                    Core.settings.put("fdgen-orewin-x", OreGenFrag.this.x);
                    Core.settings.put("fdgen-orewin-y", OreGenFrag.this.y);
                }
            });
            top.button(Icon.cancel, Styles.cleari, () -> setOpen(false)).size(36f);
        }).growX().row();
        add(body).growX();

        oreDialog.hidden(this::rebuild);
        OreDialog.removeListeners.add(i -> gen.orePresets = OrePreset.removeBit(gen.orePresets, i));
        Events.run(Trigger.update, this::reparent);
        rebuild();
    }

    public void toggle(){
        setOpen(!open);
    }

    public void setOpen(boolean value){
        open = value;
        selector.selecting = false;
        if(!open) GenStore.writeSection("oreWindow", GenStore.fields(gen));
    }

    boolean inEditor(){
        return ui.editor != null && ui.editor.isShown();
    }

    /** Окно живёт в открытом редакторе карт или в HUD при редактировании в игре. */
    void reparent(){
        Group target = ui == null || ui.editor == null ? null :
            inEditor() ? ui.editor :
            state.isGame() && state.rules.editor ? ui.hudGroup : null;
        if(!open || target == null){
            if(parent != null) remove();
            if(selector.parent != null) selector.remove();
            return;
        }
        if(parent != target){
            target.addChild(selector);
            target.addChild(this);
            //другая карта / переход редактор <-> игра: пересчитать симметрию и статистику
            rebuild();
            if(!positioned){
                setPosition(Core.settings.getFloat("fdgen-orewin-x", 20f), Core.settings.getFloat("fdgen-orewin-y", Core.graphics.getHeight() / 2f));
                positioned = true;
            }
            keepInside();
        }
        selector.toFront();
        toFront();
    }

    void keepInside(){
        setPosition(Mathf.clamp(x, 0, Math.max(0, Core.graphics.getWidth() - width)), Mathf.clamp(y, 0, Math.max(0, Core.graphics.getHeight() - height)));
    }

    void rebuild(){
        if(world.tiles != null && world.tiles.width > 0){
            detected = OreLayerGen.detectSym();
            if(region != null && (region[2] >= world.width() || region[3] >= world.height())) region = null;
        }
        body.clear();
        body.defaults().left().pad(2f);

        body.table(s -> {
            s.left();
            s.add("@fdgen.seed").padRight(6f);
            s.field(gen.seed + "", text -> {
                if(Strings.canParseInt(text)) gen.seed = Strings.parseInt(text);
            }).width(120f).valid(Strings::canParseInt);
        }).row();

        body.add("@fdgen.ores.preset").color(Color.lightGray).row();
        body.table(s -> {
            s.left();
            //каждый пресет включается отдельно, можно несколько; ни одного - только очистка руд
            for(int i = 0; i < Math.min(OrePreset.all().size, 31); i++){
                int bit = 1 << i;
                s.button(OrePreset.all().get(i).localized(), Styles.flatTogglet, () -> gen.orePresets ^= bit).size(105f, 38f).checked(b -> (gen.orePresets & bit) != 0);
                if(i % 2 == 1) s.row();
            }
            s.button(Icon.settings, Styles.cleari, oreDialog::show).size(38f).tooltip("@fdgen.ores.presets");
        }).row();

        body.table(s -> {
            s.left();
            s.add("@fdgen.ores").padRight(6f);
            s.field(Strings.autoFixed(gen.ores, 2), text -> {
                float v = Strings.parseFloat(text, Float.NaN);
                if(v >= 0f && v <= 10f) gen.ores = v;
            }).width(80f).valid(text -> {
                float v = Strings.parseFloat(text, Float.NaN);
                return v >= 0f && v <= 10f;
            });
        }).row();
        body.check("@fdgen.ores.layer.clear", gen.clear, v -> gen.clear = v).row();

        //симметрия: авто (по ядрам) или вручную
        body.add("@fdgen.sym").color(Color.lightGray).row();
        body.table(s -> {
            s.left();
            s.button(Core.bundle.format("fdgen.sym.auto", Core.bundle.get("fdgen.sym." + detected.name())), Styles.flatTogglet, () -> gen.autoSym = true)
                .size(214f, 36f).checked(b -> gen.autoSym).colspan(2).row();
            int i = 0;
            for(Sym sym : Sym.values()){
                s.button("@fdgen.sym." + sym.name(), Styles.flatTogglet, () -> {
                    gen.autoSym = false;
                    gen.sym = sym;
                }).size(105f, 36f).checked(b -> !gen.autoSym && gen.sym == sym);
                if(++i % 2 == 0) s.row();
            }
        }).row();

        //область
        body.table(s -> {
            s.left();
            s.label(() -> selector.selecting ? Core.bundle.get("fdgen.area.selecting") :
                region == null ? Core.bundle.get("fdgen.area.all") :
                Core.bundle.format("fdgen.area.rect", region[0], region[1], region[2], region[3], region[2] - region[0] + 1, region[3] - region[1] + 1))
                .color(Pal.accent).width(170f).wrap();
            s.button(Icon.resize, Styles.cleari, () -> selector.selecting = !selector.selecting).size(36f)
                .checked(b -> selector.selecting).tooltip("@fdgen.area.select");
            s.button(Icon.cancel, Styles.cleari, () -> region = null).size(36f).disabled(b -> region == null).tooltip("@fdgen.area.clear");
        }).row();

        body.table(b -> {
            b.defaults().height(46f);
            b.button("@fdgen.generate", Icon.pick, this::generate).width(190f);
            //новый сид и сразу перегенерировать
            b.button(Icon.refresh, Styles.cleari, () -> {
                gen.seed = Mathf.random(0, 999_999);
                rebuild();
                generate();
            }).width(46f).padLeft(4f).tooltip("@fdgen.seed.random");
        }).padTop(4f).row();

        body.table(h -> {
            h.left();
            h.add("@fdgen.stats").color(Pal.accent).growX().left();
            h.button(Icon.refresh, Styles.cleari, this::updateStats).size(32f).tooltip("@fdgen.stats.refresh");
        }).growX().padTop(6f).row();
        body.add(stats).growX().row();
        updateStats();
        pack();
    }

    void generate(){
        ui.loadAnd(() -> {
            try{
                OreLayerGen.apply(gen.generate(region));
                GenStore.writeSection("oreWindow", GenStore.fields(gen));
                updateStats();
            }catch(Throwable e){
                ui.showException("@fdgen.error", e);
                Log.err(e);
            }
        });
    }

    /** Список ресурсов на карте: руды (в т.ч. в стенах), ресурсные полы и стены - по убыванию. */
    void updateStats(){
        stats.clear();
        stats.defaults().left().pad(1f);
        if(world.tiles == null) return;
        IntIntMap counts = new IntIntMap();
        for(Tile t : world.tiles){
            if(t.overlay() instanceof OreBlock) counts.increment(t.overlayID());
            if(OrePreset.resourceFloor(t.floor())) counts.increment(t.floorID());
            if(OrePreset.resourceWall(t.block())) counts.increment(t.blockID());
        }
        Seq<Block> blocks = new Seq<>();
        for(IntIntMap.Entry e : counts.entries()) blocks.add(content.block(e.key));
        blocks.sort(bl -> -counts.get(bl.id));
        if(blocks.isEmpty()) stats.add("@fdgen.stats.empty").color(Color.lightGray);
        //компактно: иконка + число, по 4 в ряд, название во всплывающей подсказке
        int i = 0;
        for(Block bl : blocks){
            stats.table(cell -> {
                cell.left();
                cell.image(bl.uiIcon).size(24f).padRight(3f);
                cell.add(UI.formatAmount(counts.get(bl.id))).color(Color.lightGray);
            }).width(58f).tooltip(bl.localizedName);
            if(++i % 4 == 0) stats.row();
        }
        pack();
    }

    /** Прозрачный слой во весь экран: рамка области, а в режиме выделения - протянуть мышью по карте. */
    class Selector extends Element{
        boolean selecting, dragging;
        final Vec2 v = new Vec2();
        int sx, sy, ex, ey;

        Selector(){
            addListener(new InputListener(){
                @Override
                public boolean touchDown(InputEvent e, float x, float y, int p, KeyCode b){
                    if(!selecting) return false;
                    tile(e.stageX, e.stageY);
                    sx = ex = (int)v.x;
                    sy = ey = (int)v.y;
                    dragging = true;
                    return true;
                }

                @Override
                public void touchDragged(InputEvent e, float x, float y, int p){
                    tile(e.stageX, e.stageY);
                    ex = (int)v.x;
                    ey = (int)v.y;
                }

                @Override
                public void touchUp(InputEvent e, float x, float y, int p, KeyCode b){
                    dragging = false;
                    selecting = false;
                    int w = world.width(), h = world.height();
                    int x0 = Mathf.clamp(Math.min(sx, ex), 0, w - 1), x1 = Mathf.clamp(Math.max(sx, ex), 0, w - 1);
                    int y0 = Mathf.clamp(Math.min(sy, ey), 0, h - 1), y1 = Mathf.clamp(Math.max(sy, ey), 0, h - 1);
                    region = new int[]{x0, y0, x1, y1};
                }
            });
        }

        /** Сцена -> тайл (в v). */
        void tile(float stageX, float stageY){
            if(inEditor()){
                ui.editor.getView().stageToTile(stageX, stageY, v);
            }else{
                Core.camera.unproject(v.set(stageX, stageY));
                v.set(v.x / tilesize + 0.5f, v.y / tilesize + 0.5f);
            }
            v.set(Mathf.floor(v.x), Mathf.floor(v.y));
        }

        /** Угол тайла -> сцена (в v). */
        Vec2 stage(float tx, float ty){
            if(inEditor()) return ui.editor.getView().tileToStage(tx, ty, v);
            return Core.camera.project(v.set((tx - 0.5f) * tilesize, (ty - 0.5f) * tilesize));
        }

        @Override
        public void act(float delta){
            super.act(delta);
            setBounds(0, 0, Core.graphics.getWidth(), Core.graphics.getHeight());
            touchable = selecting ? Touchable.enabled : Touchable.disabled;
        }

        @Override
        public void draw(){
            int x0, y0, x1, y1;
            if(dragging){
                x0 = Math.min(sx, ex);
                y0 = Math.min(sy, ey);
                x1 = Math.max(sx, ex);
                y1 = Math.max(sy, ey);
            }else if(region != null){
                x0 = region[0];
                y0 = region[1];
                x1 = region[2];
                y1 = region[3];
            }else{
                return;
            }
            Vec2 a = stage(x0, y0);
            float ax = a.x, ay = a.y;
            Vec2 c = stage(x1 + 1, y1 + 1);
            Draw.color(Pal.accent, 0.12f * parentAlpha);
            Fill.crect(ax, ay, c.x - ax, c.y - ay);
            Draw.color(Pal.accent, parentAlpha);
            Lines.stroke(2f);
            Lines.rect(ax, ay, c.x - ax, c.y - ay);
            Draw.reset();
        }
    }
}
