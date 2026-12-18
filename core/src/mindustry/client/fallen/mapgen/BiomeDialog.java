package mindustry.client.fallen.mapgen;

import arc.func.*;
import arc.graphics.*;
import arc.scene.style.*;
import arc.scene.ui.layout.*;
import arc.struct.*;
import mindustry.gen.*;
import mindustry.graphics.*;
import mindustry.ui.*;
import mindustry.ui.dialogs.*;
import mindustry.world.*;

import static mindustry.Vars.*;

/** Редактор биомов: списки полов/стен, вода, стена и полы города. Сохраняется при закрытии. */
public class BiomeDialog extends BaseDialog{
    int selected;
    final Table list = new Table(), edit = new Table();

    public BiomeDialog(){
        super("@fdgen.biomes");
        addCloseButton();
        buttons.button("@fdgen.biomes.reset", Icon.refresh, () -> ui.showConfirm("@fdgen.biomes.reset", "@fdgen.biomes.reset.confirm", () -> {
            Biome.reset();
            selected = 0;
            rebuild();
        })).size(210f, 64f);

        cont.table(left -> {
            left.pane(list).width(230f).growY().row();
            left.table(b -> {
                b.defaults().size(110f, 50f);
                b.button("@fdgen.biomes.new", Icon.add, () -> {
                    Seq<Biome> all = Biome.all();
                    all.add(all.get(selected).copy(all.get(selected).localized() + " 2"));
                    selected = all.size - 1;
                    rebuild();
                });
                b.button("@fdgen.biomes.delete", Icon.trash, () -> {
                    Biome.all().remove(selected);
                    selected = Math.max(0, selected - 1);
                    rebuild();
                }).disabled(x -> Biome.all().size <= 1);
            }).padTop(6f);
        }).growY().top();
        cont.pane(edit).grow().top().padLeft(10f);

        shown(this::rebuild);
        hidden(Biome::save);
    }

    void rebuild(){
        Seq<Biome> all = Biome.all();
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

        Biome b = all.get(selected);
        edit.clear();
        edit.top().left().defaults().left().pad(4f);
        if(!b.isBuiltin()){
            edit.add("@fdgen.biome.name").padRight(8f);
            edit.field(b.name, text -> {
                if(!text.trim().isEmpty() && !Biome.builtin.contains(text.trim())){
                    b.name = text.trim();
                    rebuildList();
                }
            }).width(250f).row();
        }
        edit.add("@fdgen.biome.hint").color(Color.lightGray).colspan(2).row();

        ObjectSet<Block> envFloors = new ObjectSet<>(), envWalls = new ObjectSet<>();
        envFloors.addAll(GenMap.envFloors());
        envWalls.addAll(GenMap.envWalls());
        Boolf<Block> floors = envFloors::contains;
        Boolf<Block> liquids = bl -> envFloors.contains(bl) && bl.asFloor().isLiquid;
        Boolf<Block> walls = envWalls::contains;
        blockList("floors", b.floors, 1, floors);
        blockList("walls", b.walls, 0, walls);
        single("shallow", () -> b.shallow, v -> b.shallow = v, liquids);
        single("deep", () -> b.deep, v -> b.deep = v, liquids);
        single("citywall", () -> b.cityWall, v -> b.cityWall = v, walls);
        blockList("cityfloors", b.cityFloors, 1, floors);
    }

    void rebuildList(){
        Seq<Biome> all = Biome.all();
        for(int i = 0; i < list.getChildren().size && i < all.size; i++){
            if(list.getChildren().get(i) instanceof arc.scene.ui.TextButton t) t.setText(all.get(i).localized());
        }
    }

    /** Список блоков: клик по блоку убирает его (но не меньше min), "+" добавляет (повтор разрешён). */
    void blockList(String key, Seq<Block> blocks, int min, Boolf<Block> filter){
        edit.add("@fdgen.biome." + key).color(Pal.accent).top().padTop(10f);
        edit.table(t -> BlockWidgets.icons(t, blocks, min, filter, this::rebuild)).growX().padTop(10f).row();
    }

    void single(String key, Prov<Block> get, Cons<Block> set, Boolf<Block> filter){
        edit.add("@fdgen.biome." + key).color(Pal.accent).padTop(10f);
        Block bl = get.get();
        edit.button(b -> {
            b.left();
            b.image(bl.uiIcon).size(32f).padRight(8f);
            b.add(bl.localizedName);
        }, Styles.cleart, () -> BlockWidgets.pick(filter, v -> {
            set.get(v);
            rebuild();
        })).height(44f).padTop(10f).row();
    }
}
