package mindustry.client.fallen.mapgen;

import arc.*;
import arc.func.*;
import arc.graphics.*;
import arc.graphics.g2d.*;
import arc.math.*;
import arc.scene.style.*;
import arc.scene.ui.*;
import arc.scene.ui.layout.*;
import arc.util.*;
import arc.util.serialization.*;
import mindustry.content.*;
import mindustry.editor.*;
import mindustry.gen.*;
import mindustry.graphics.*;
import mindustry.ui.*;
import mindustry.ui.dialogs.*;
import mindustry.world.*;
import mindustry.world.blocks.environment.*;

import java.lang.reflect.*;

import static mindustry.Vars.*;

/** Генератор ландшафта в редакторе карт: TD, выживание, PvP, картинка. */
public class TerrainGenDialog extends BaseDialog{
    enum Mode{td, survival, pvp, image}

    Mode mode = Mode.td;
    final TdGen td = new TdGen();
    final NoiseGen survival = new NoiseGen(), pvp = new NoiseGen();
    final ImageGen image = new ImageGen();

    Pixmap source;
    String sourceName = "";
    int imgW = 200, imgH = 200;
    boolean keepAspect = true;

    final Table params = new Table();
    final BiomeDialog biomeDialog = new BiomeDialog();
    final OreDialog oreDialog = new OreDialog();

    /** последняя сгенерированная для превью карта и настройки, с которыми она получена */
    GenMap preview;
    String previewKey;
    Texture previewTex;
    final Image previewImage = new Image();

    public TerrainGenDialog(){
        super("@fdgen.title");
        pvp.sym = NoiseGen.Sym.mirrorX;
        pvp.paths = true;
        loadSettings();

        cont.table(t -> {
            for(Mode m : Mode.values()){
                t.button("@fdgen.mode." + m.name(), Styles.flatTogglet, () -> {
                    mode = m;
                    rebuild();
                }).size(150f, 50f).checked(b -> mode == m);
            }
        }).row();
        cont.table(main -> {
            main.pane(params).grow().top();
            main.table(pv -> {
                pv.top();
                previewImage.setScaling(Scaling.fit);
                pv.stack(previewImage, new Table(o -> o.label(() -> preview == null ? Core.bundle.get("fdgen.preview.empty") : "")
                    .color(Color.lightGray).wrap().width(300f).get().setAlignment(Align.center))).size(420f).row();
                pv.label(() -> preview == null ? "" : preview.w + "x" + preview.h + (key().equals(previewKey) ? "" : "  [scarlet]" + Core.bundle.get("fdgen.preview.stale")))
                    .color(Pal.accent).padTop(4f).row();
                pv.button("@fdgen.preview", Icon.eye, this::refreshPreview).size(210f, 50f).padTop(4f);
            }).top().padLeft(12f);
        }).grow().padTop(8f);

        addCloseButton();
        buttons.button("@fdgen.generate", Icon.ok, () -> ui.loadAnd(() -> {
            try{
                //превью с теми же настройками уже готово - не генерируем заново
                GenMap map = preview != null && key().equals(previewKey) ? preview : build();
                if(map == null) return;
                map.apply();
                hide();
            }catch(Throwable e){
                ui.showException("@fdgen.error", e);
                Log.err(e);
            }
        })).size(210f, 64f);

        shown(this::rebuild);
        hidden(this::saveSettings);
        biomeDialog.hidden(this::rebuild);
        oreDialog.hidden(this::rebuild);
        OreDialog.removeListeners.add(i -> {
            td.orePresets = OrePreset.removeBit(td.orePresets, i);
            survival.orePresets = OrePreset.removeBit(survival.orePresets, i);
            pvp.orePresets = OrePreset.removeBit(pvp.orePresets, i);
        });
    }

    /** Последние настройки генераторов: terrain-gen/settings.json (картинка не запоминается). */
    void loadSettings(){
        Jval json = GenStore.read(GenStore.settingsFile());
        if(json == null || !json.isObject()) return;
        try{
            mode = Mode.valueOf(json.getString("mode", mode.name()));
        }catch(IllegalArgumentException ignored){}
        GenStore.readFields(json.get("td"), td);
        GenStore.readFields(json.get("survival"), survival);
        GenStore.readFields(json.get("pvp"), pvp);
        GenStore.readFields(json.get("image"), image);
        keepAspect = json.getBool("keepAspect", keepAspect);
    }

    void saveSettings(){
        //в том же файле раздел окна генератора руд - его не затираем
        Jval json = GenStore.read(GenStore.settingsFile());
        if(json == null || !json.isObject()) json = Jval.newObject();
        json.put("mode", mode.name());
        json.put("td", GenStore.fields(td));
        json.put("survival", GenStore.fields(survival));
        json.put("pvp", GenStore.fields(pvp));
        json.put("image", GenStore.fields(image));
        json.put("keepAspect", keepAspect);
        GenStore.write(GenStore.settingsFile(), json);
    }

    void refreshPreview(){
        ui.loadAnd(() -> {
            try{
                String k = key();
                GenMap map = build();
                if(map == null) return;
                preview = map;
                previewKey = k;
                Pixmap pix = render(map);
                if(previewTex != null) previewTex.dispose();
                previewTex = new Texture(pix);
                pix.dispose();
                previewImage.setDrawable(new TextureRegionDrawable(new TextureRegion(previewTex)));
            }catch(Throwable e){
                ui.showException("@fdgen.error", e);
                Log.err(e);
            }
        });
    }

    /** Настройки текущего режима строкой: публичные поля генератора + биом / картинка. */
    String key(){
        Object gen = switch(mode){
            case td -> td;
            case survival -> survival;
            case pvp -> pvp;
            case image -> image;
        };
        StringBuilder sb = new StringBuilder(mode.name());
        for(Field f : gen.getClass().getFields()){
            if(Modifier.isStatic(f.getModifiers())) continue;
            try{
                sb.append(';').append(f.getName()).append('=').append(f.get(gen));
                if(f.getName().equals("biome")) sb.append(Biome.get(f.getInt(gen)).key());
                if(f.getName().equals("orePresets")) sb.append(OrePreset.key(f.getInt(gen)));
            }catch(IllegalAccessException ignored){}
        }
        if(mode == Mode.image) sb.append(';').append(System.identityHashCode(source)).append(';').append(imgW).append('x').append(imgH);
        return sb.toString();
    }

    /** Картинка карты как на миникарте: стены, руда, пол; ядра цветом команды, спавны красным. */
    public static Pixmap render(GenMap m){
        Pixmap pix = new Pixmap(m.w, m.h);
        for(int y = 0; y < m.h; y++){
            for(int x = 0; x < m.w; x++){
                int i = x + y * m.w, c;
                Block wall = content.block(m.block[i]), ore = content.block(m.ore[i]), floor = content.block(m.floor[i]);
                boolean wallOre = ore instanceof OreBlock o && o.wallOre;
                if(wall != Blocks.air){
                    c = wallOre ? ore.mapColor.rgba() : wall instanceof ColoredWall ? m.extra[i] | 0xff : wall.mapColor.rgba();
                }else if(ore != Blocks.air && !wallOre){
                    c = ore.mapColor.rgba();
                }else{
                    c = floor instanceof ColoredFloor ? m.extra[i] | 0xff : floor.mapColor.rgba();
                }
                pix.set(x, m.h - 1 - y, c);
            }
        }
        for(GenMap.CoreSpot core : m.cores){
            int off = -(core.block.size - 1) / 2;
            pix.fillRect(core.x + off, m.h - 1 - (core.y + off + core.block.size - 1), core.block.size, core.block.size, core.team.color.rgba());
        }
        //спавны заметнее: квадрат вокруг
        int r = Math.max(2, Math.max(m.w, m.h) / 140);
        for(int i = 0; i < m.w * m.h; i++){
            if(m.ore[i] == Blocks.spawn.id) pix.fillRect(i % m.w - r, m.h - 1 - i / m.w - r, r * 2 + 1, r * 2 + 1, Color.scarlet.rgba());
        }
        return pix;
    }

    GenMap build(){
        return switch(mode){
            case td -> td.generate();
            case survival -> survival.generate();
            case pvp -> pvp.generate();
            case image -> {
                if(source == null){
                    ui.showInfo("@fdgen.image.none");
                    yield null;
                }
                yield image.generate(source, imgW, imgH);
            }
        };
    }

    void rebuild(){
        params.clear();
        params.defaults().left().pad(3f);
        Table t = params;
        switch(mode){
            case td -> {
                t.add("@fdgen.td.layout");
                t.table(s -> {
                    for(TdGen.Layout l : TdGen.Layout.values()){
                        s.button("@fdgen.td.layout." + l.name(), Styles.flatTogglet, () -> {
                            td.layout = l;
                            rebuild();
                        }).size(150f, 40f).checked(b -> td.layout == l);
                    }
                }).row();
                t.add("@fdgen.td.layout." + td.layout.name() + ".desc").color(Color.lightGray).colspan(2).row();
                TdGen.Layout l = td.layout;
                boolean castle = l == TdGen.Layout.castle, maze = castle || l == TdGen.Layout.grid;
                intField(t, "size", () -> td.size, v -> td.size = v, 300, MapResizeDialog.maxSize);
                seedField(t, () -> td.seed, v -> td.seed = v);
                biomes(t, () -> td.biome, v -> td.biome = v);
                intField(t, "td.sides", () -> td.sides, v -> {
                    boolean had = td.sides >= 3;
                    td.sides = v;
                    if(had != v >= 3) rebuild();
                }, 0, 20);
                if(td.sides >= 3) floatField(t, "td.city", () -> td.city, v -> td.city = v, 0.2f, 0.5f);
                intField(t, "td.step", () -> td.step, v -> td.step = v, 8, 60);
                if(castle){
                    intField(t, "td.s0", () -> td.s0, v -> td.s0 = v, 2, 64);
                    intField(t, "td.minarc", () -> td.minArc, v -> td.minArc = v, 6, 100);
                }
                intField(t, "td.gates", () -> td.gates, v -> td.gates = v, 1, 12);
                if(castle) intField(t, "td.bridges", () -> td.bridges, v -> td.bridges = v, 1, 6);
                intField(t, "td.cores", () -> td.cores, v -> td.cores = v, 0, 64);
                if(castle) intField(t, "td.canals", () -> td.canals, v -> td.canals = v, 0, 12);
                if(l == TdGen.Layout.spiral) intField(t, "td.shortcuts", () -> td.shortcuts, v -> td.shortcuts = v, 0, 64);
                if(maze){
                    floatField(t, "td.loops", () -> td.loops, v -> td.loops = v, 0f, 1f);
                    intField(t, "td.trim", () -> td.trim, v -> td.trim = v, 0, 20);
                }
                floatField(t, "td.wind", () -> td.wind, v -> td.wind = v, 0f, 400f);
                if(maze) check(t, "td.dfs", () -> td.dfs, v -> td.dfs = v);
                check(t, "td.roadwalls", () -> td.roadWalls, v -> td.roadWalls = v);
                orePresets(t, () -> td.orePresets, v -> td.orePresets = v);
                floatField(t, "ores", () -> td.ores, v -> td.ores = v, 0f, 10f);
            }
            case survival, pvp -> {
                NoiseGen g = mode == Mode.survival ? survival : pvp;
                t.add(mode == Mode.survival ? "@fdgen.survival.desc" : "@fdgen.pvp.desc").color(Color.lightGray).colspan(2).row();
                intField(t, "width", () -> g.width, v -> g.width = v, 50, MapResizeDialog.maxSize);
                if(mode == Mode.survival || g.sym != NoiseGen.Sym.rot4){
                    intField(t, "height", () -> g.height, v -> g.height = v, 50, MapResizeDialog.maxSize);
                }
                seedField(t, () -> g.seed, v -> g.seed = v);
                biomes(t, () -> g.biome, v -> g.biome = v);
                floatField(t, "scale", () -> g.scale, v -> g.scale = v, 5f, 500f);
                floatField(t, "walls", () -> g.walls, v -> g.walls = v, 0f, 0.7f);
                floatField(t, "water", () -> g.water, v -> g.water = v, 0f, 0.6f);
                floatField(t, "ores", () -> g.ores, v -> g.ores = v, 0f, 10f);
                if(mode == Mode.survival){
                    intField(t, "spawns", () -> g.spawns, v -> g.spawns = v, 0, 16);
                }else{
                    t.add("@fdgen.sym");
                    t.table(s -> {
                        int i = 0;
                        for(NoiseGen.Sym sym : NoiseGen.Sym.values()){
                            if(sym == NoiseGen.Sym.none) continue;
                            s.button("@fdgen.sym." + sym.name(), Styles.flatTogglet, () -> {
                                g.sym = sym;
                                rebuild();
                            }).size(150f, 40f).checked(b -> g.sym == sym);
                            if(++i % 3 == 0) s.row();
                        }
                    }).row();
                }
                check(t, "paths", () -> g.paths, v -> g.paths = v);
                orePresets(t, () -> g.orePresets, v -> g.orePresets = v);
            }
            case image -> {
                t.add("@fdgen.image.desc").color(Color.lightGray).colspan(2).row();
                t.button("@fdgen.image.pick", Icon.fileImage, () -> FileChooser.open("png", "jpg", "jpeg", "bmp").submit(file -> {
                    try{
                        Pixmap pix = new Pixmap(file);
                        if(source != null) source.dispose();
                        source = pix;
                        sourceName = file.name();
                        imgW = Math.min(source.width, MapResizeDialog.maxSize);
                        imgH = Math.max(1, Math.round(imgW * (float)source.height / source.width));
                        if(imgH > MapResizeDialog.maxSize){
                            imgH = MapResizeDialog.maxSize;
                            imgW = Math.max(1, Math.round(imgH * (float)source.width / source.height));
                        }
                        rebuild();
                    }catch(Throwable e){
                        ui.showException("@editor.errorload", e);
                        Log.err(e);
                    }
                })).size(300f, 50f).colspan(2).row();
                t.label(() -> source == null ? Core.bundle.get("fdgen.image.none") : sourceName + " [lightgray](" + source.width + "x" + source.height + ")")
                    .color(Pal.accent).colspan(2).row();
                check(t, "image.aspect", () -> keepAspect, v -> {
                    keepAspect = v;
                    fitHeight();
                    rebuild();
                });
                intField(t, "width", () -> imgW, v -> {
                    imgW = v;
                    fitHeight();
                }, 10, MapResizeDialog.maxSize);
                if(keepAspect){
                    t.add("@fdgen.height");
                    t.label(() -> imgH + "").row();
                }else{
                    intField(t, "height", () -> imgH, v -> imgH = v, 10, MapResizeDialog.maxSize);
                }
                check(t, "image.exact", () -> image.exact, v -> {
                    image.exact = v;
                    rebuild();
                });
                check(t, "image.walls", () -> image.walls, v -> image.walls = v);
                if(!image.exact) check(t, "image.liquids", () -> image.liquids, v -> image.liquids = v);
            }
        }
    }

    void fitHeight(){
        if(keepAspect && source != null){
            imgH = Math.max(1, Math.min(MapResizeDialog.maxSize, Math.round(imgW * (float)source.height / source.width)));
        }
    }

    // ---------------------------------------------------------------- виджеты

    void intField(Table t, String key, Intp get, Intc set, int min, int max){
        t.add("@fdgen." + key);
        t.field(get.get() + "", text -> {
            if(Strings.canParseInt(text)){
                int v = Strings.parseInt(text);
                if(v >= min && v <= max) set.get(v);
            }
        }).width(160f).valid(text -> Strings.canParseInt(text) && Strings.parseInt(text) >= min && Strings.parseInt(text) <= max).row();
    }

    /** Поле сида + кнопка случайного сида (сразу обновляет превью). */
    void seedField(Table t, Intp get, Intc set){
        t.add("@fdgen.seed");
        t.table(s -> {
            s.field(get.get() + "", text -> {
                if(Strings.canParseInt(text)) set.get(Strings.parseInt(text));
            }).width(160f).valid(Strings::canParseInt);
            s.button(Icon.refresh, Styles.cleari, () -> {
                set.get(Mathf.random(0, 999_999));
                rebuild();
                refreshPreview();
            }).size(40f).padLeft(4f).tooltip("@fdgen.seed.random");
        }).row();
    }

    void floatField(Table t, String key, Floatp get, Floatc set, float min, float max){
        t.add("@fdgen." + key);
        t.field(Strings.autoFixed(get.get(), 3), text -> {
            float v = Strings.parseFloat(text, Float.NaN);
            if(v >= min && v <= max) set.get(v);
        }).width(160f).valid(text -> {
            float v = Strings.parseFloat(text, Float.NaN);
            return v >= min && v <= max;
        }).row();
    }

    void check(Table t, String key, Boolp get, Boolc set){
        t.check("@fdgen." + key, get.get(), set).colspan(2).row();
    }

    void biomes(Table t, Intp get, Intc set){
        t.add("@fdgen.biome");
        t.table(s -> {
            int i = 0;
            for(; i < Biome.all().size; i++){
                int k = i;
                s.button(Biome.all().get(i).localized(), Styles.flatTogglet, () -> set.get(k)).size(110f, 40f).checked(b -> get.get() == k);
                if(i % 3 == 2) s.row();
            }
            s.button(Icon.settings, Styles.cleari, biomeDialog::show).size(40f).tooltip("@fdgen.biomes");
        }).row();
    }

    void orePresets(Table t, Intp get, Intc set){
        //каждый пресет включается отдельно, можно несколько; ни одного - без руды
        t.add("@fdgen.ores.preset");
        t.table(s -> {
            for(int i = 0; i < Math.min(OrePreset.all().size, 31); i++){
                int bit = 1 << i;
                s.button(OrePreset.all().get(i).localized(), Styles.flatTogglet, () -> set.get(get.get() ^ bit)).size(110f, 40f).checked(b -> (get.get() & bit) != 0);
                if(i % 3 == 2) s.row();
            }
            s.button(Icon.settings, Styles.cleari, oreDialog::show).size(40f).tooltip("@fdgen.ores.presets");
        }).row();
    }
}
