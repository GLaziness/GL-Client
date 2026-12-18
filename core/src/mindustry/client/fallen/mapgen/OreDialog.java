package mindustry.client.fallen.mapgen;

import arc.*;
import arc.func.*;
import arc.graphics.*;
import arc.scene.ui.*;
import arc.scene.ui.layout.*;
import arc.struct.*;
import arc.util.*;
import mindustry.gen.*;
import mindustry.graphics.*;
import mindustry.ui.*;
import mindustry.ui.dialogs.*;
import mindustry.world.*;
import mindustry.world.blocks.environment.*;

import static mindustry.Vars.*;

/** Редактор пресетов руд: правила (руды, ресурсные полы/стены, вулканы) с поверхностями. Сохраняется при закрытии. */
public class OreDialog extends BaseDialog{
    int selected;
    final Table list = new Table(), edit = new Table();
    /** вызываются с индексом удалённого пресета - чтобы поправить маски включённых пресетов (у всех окон) */
    static final Seq<Intc> removeListeners = new Seq<>();
    /** скопированный список поверхностей (общий для всех пресетов); clipWall - это стены, а не полы */
    static Seq<Block> surfaceClip;
    static boolean clipWall, clipExclude;

    public OreDialog(){
        super("@fdgen.ores.presets");
        addCloseButton();
        buttons.button("@fdgen.ores.reset", Icon.refresh, () -> ui.showConfirm("@fdgen.ores.reset", "@fdgen.ores.reset.confirm", () -> {
            OrePreset.reset();
            selected = 0;
            rebuild();
        })).size(210f, 64f);

        cont.table(left -> {
            left.pane(list).width(230f).growY().row();
            left.table(b -> {
                b.defaults().size(110f, 50f);
                b.button("@fdgen.biomes.new", Icon.add, () -> {
                    Seq<OrePreset> all = OrePreset.all();
                    all.add(all.get(selected).copy(all.get(selected).localized() + " 2"));
                    selected = all.size - 1;
                    rebuild();
                });
                b.button("@fdgen.biomes.delete", Icon.trash, () -> {
                    OrePreset.all().remove(selected);
                    for(Intc l : removeListeners) l.get(selected);
                    selected = Math.max(0, selected - 1);
                    rebuild();
                }).disabled(x -> OrePreset.all().size <= 1);
            }).padTop(6f);
        }).growY().top();
        cont.pane(edit).grow().top().padLeft(10f);

        shown(this::rebuild);
        hidden(OrePreset::save);
    }

    void rebuild(){
        Seq<OrePreset> all = OrePreset.all();
        selected = Math.min(selected, all.size - 1);
        list.clear();
        list.top();
        for(int i = 0; i < all.size; i++){
            int k = i;
            list.button(all.get(i).localized(), Styles.flatTogglet, () -> {
                selected = k;
                rebuild();
            }).size(220f, 44f).checked(selected == i).row();
        }

        OrePreset p = all.get(selected);
        ObjectSet<Block> envFloors = new ObjectSet<>(), envWalls = new ObjectSet<>();
        envFloors.addAll(GenMap.envFloors());
        envWalls.addAll(GenMap.envWalls());
        Boolf<Block> dryFloors = bl -> envFloors.contains(bl) && !bl.asFloor().isLiquid;
        Boolf<Block> walls = envWalls::contains;
        Boolf<Block> anyOre = OrePreset::placeable;

        edit.clear();
        edit.top().left().defaults().left().pad(4f);
        if(!p.isBuiltin()){
            edit.table(n -> {
                n.add("@fdgen.biome.name").padRight(8f);
                n.field(p.name, text -> {
                    if(!text.trim().isEmpty() && !OrePreset.builtin.contains(text.trim())){
                        p.name = text.trim();
                        for(int i = 0; i < list.getChildren().size && i < all.size; i++){
                            if(list.getChildren().get(i) instanceof TextButton t) t.setText(all.get(i).localized());
                        }
                    }
                }).width(250f);
            }).row();
        }

        edit.add("@fdgen.ores.rules").color(Pal.accent).padTop(6f).row();
        edit.add("@fdgen.ores.hint").color(Color.lightGray).wrap().width(560f).row();
        for(int r = 0; r < p.rules.size; r++){
            int idx = r;
            OrePreset.Rule rule = p.rules.get(r);
            edit.table(Tex.pane, row -> {
                row.left().defaults().left().pad(2f);
                row.table(top -> {
                    top.left().defaults().padRight(6f);
                    boolean vent = rule.kind() == OrePreset.Kind.vent;
                    top.button(b -> {
                        b.image(rule.ore.uiIcon).size(32f).padRight(6f);
                        b.add(vent ? Core.bundle.get("fdgen.vents") : rule.ore.localizedName).width(170f).wrap();
                    }, Styles.cleart, () -> BlockWidgets.pick(anyOre, v -> {
                        //пол <-> стена: старые поверхности не подходят
                        boolean wasWall = rule.wall();
                        rule.ore = v;
                        if(rule.wall() != wasWall) rule.surfaces.clear();
                        rebuild();
                    })).height(44f);
                    top.add("@fdgen.ores.kind." + rule.kind().name()).color(Color.lightGray);
                    if(vent){
                        //у вулканов - количество штук, размера жил нет
                        top.add("@fdgen.ores.count");
                        numField(top, rule.amount, v -> rule.amount = v, 0f, 200f);
                        top.add("-").padLeft(-2f);
                        numField(top, rule.amountTo, v -> rule.amountTo = v, 0f, 200f);
                    }else{
                        top.add("@fdgen.ores.amount");
                        numField(top, rule.amount, v -> rule.amount = v, 0f, 100f);
                        top.add("-").padLeft(-2f);
                        numField(top, rule.amountTo, v -> rule.amountTo = v, 0f, 100f);
                        top.add("@fdgen.ores.scale").padLeft(6f);
                        numField(top, rule.scale, v -> rule.scale = v, 2f, 200f);
                        top.add("-").padLeft(-2f);
                        numField(top, rule.scaleTo, v -> rule.scaleTo = v, 2f, 200f);
                        top.add("@fdgen.ores.patches").padLeft(6f).tooltip("@fdgen.ores.patches.hint");
                        numField(top, rule.patches, v -> rule.patches = (int)v, 0f, 9999f);
                    }
                    top.button(Icon.upOpen, Styles.cleari, () -> {
                        p.rules.swap(idx, idx - 1);
                        rebuild();
                    }).size(36f).disabled(b -> idx == 0);
                    top.button(Icon.downOpen, Styles.cleari, () -> {
                        p.rules.swap(idx, idx + 1);
                        rebuild();
                    }).size(36f).disabled(b -> idx == p.rules.size - 1);
                    top.button(Icon.copy, Styles.cleari, () -> {
                        p.rules.insert(idx + 1, rule.copy());
                        rebuild();
                    }).size(36f).tooltip("@fdgen.ores.duplicate");
                    top.button(Icon.trash, Styles.cleari, () -> {
                        p.rules.remove(idx);
                        rebuild();
                    }).size(36f);
                }).row();
                row.table(s -> surfaces(s, rule.surfaces, () -> rule.exclude, v -> rule.exclude = v, rule.wall(), rule.wall() ? walls : dryFloors));
            }).growX().padTop(4f).row();
        }
        edit.button("@fdgen.ores.add", Icon.add, () -> BlockWidgets.pick(anyOre, v -> {
            OrePreset.Rule r = new OrePreset.Rule(v, 2f, 14f, new Seq<>());
            if(r.wall()) r.amount = r.amountTo = r.scale = r.scaleTo = 10f;
            if(r.kind() == OrePreset.Kind.vent) r = OrePreset.ventRule(6, 10);
            p.rules.add(r);
            rebuild();
        })).size(220f, 50f).padTop(4f).row();

    }

    /**
     * Строка поверхностей: переключатель "Только на" / "Кроме", иконки, копировать / вставить
     * (вставка только того же вида: полы к полам, стены к стенам; режим копируется вместе со списком).
     */
    void surfaces(Table s, Seq<Block> list, Boolp exclude, Boolc setExclude, boolean wall, Boolf<Block> filter){
        s.left();
        s.button(exclude.get() ? "@fdgen.ores.surfaces.except" : "@fdgen.ores.surfaces", Styles.flatBordert, () -> {
            setExclude.get(!exclude.get());
            rebuild();
        }).height(36f).minWidth(110f).padRight(6f).tooltip("@fdgen.ores.surfaces.mode");
        s.table(ic -> BlockWidgets.icons(ic, list, 0, filter, this::rebuild));
        if(list.isEmpty()) s.add("@fdgen.ores.surfaces.any").color(Color.lightGray).padLeft(6f);
        s.button(Icon.copy, Styles.cleari, () -> {
            surfaceClip = list.copy();
            clipWall = wall;
            clipExclude = exclude.get();
            rebuild();
        }).size(36f).padLeft(8f).disabled(b -> list.isEmpty()).tooltip("@fdgen.ores.surfaces.copy");
        s.button(Icon.paste, Styles.cleari, () -> {
            list.set(surfaceClip);
            setExclude.get(clipExclude);
            rebuild();
        }).size(36f).disabled(b -> surfaceClip == null || clipWall != wall).tooltip("@fdgen.ores.surfaces.paste");
    }

    static void numField(Table t, float value, Floatc set, float min, float max){
        t.field(Strings.autoFixed(value, 2), text -> {
            float v = Strings.parseFloat(text, Float.NaN);
            if(v >= min && v <= max) set.get(v);
        }).width(64f).valid(text -> {
            float v = Strings.parseFloat(text, Float.NaN);
            return v >= min && v <= max;
        });
    }
}
