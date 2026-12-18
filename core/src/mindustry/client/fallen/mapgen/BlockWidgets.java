package mindustry.client.fallen.mapgen;

import arc.func.*;
import arc.scene.style.*;
import arc.scene.ui.layout.*;
import arc.struct.*;
import mindustry.gen.*;
import mindustry.ui.*;
import mindustry.ui.dialogs.*;
import mindustry.world.*;

import static mindustry.Vars.*;

/** Общие виджеты редакторов биомов и руд: выбор блока из сетки, список блоков иконками. */
public class BlockWidgets{

    /** Окно с сеткой подходящих блоков; выбор закрывает окно. */
    public static void pick(Boolf<Block> filter, Cons<Block> done){
        BaseDialog d = new BaseDialog("@fdgen.biome.pick");
        d.addCloseButton();
        d.cont.pane(p -> {
            int i = 0;
            for(Block bl : content.blocks()){
                if(!filter.get(bl)) continue;
                p.button(new TextureRegionDrawable(bl.uiIcon), Styles.cleari, 40f, () -> {
                    done.get(bl);
                    d.hide();
                }).size(52f).tooltip(bl.localizedName);
                if(++i % 12 == 0) p.row();
            }
        });
        d.show();
    }

    /** Иконки блоков: клик убирает (но не меньше min), "+" добавляет (повтор разрешён). */
    public static void icons(Table t, Seq<Block> blocks, int min, Boolf<Block> filter, Runnable changed){
        t.left();
        int i = 0;
        for(int k = 0; k < blocks.size; k++){
            int idx = k;
            Block bl = blocks.get(k);
            t.button(new TextureRegionDrawable(bl.uiIcon), Styles.cleari, 32f, () -> {
                if(blocks.size > min){
                    blocks.remove(idx);
                    changed.run();
                }
            }).size(44f).tooltip(bl.localizedName);
            if(++i % 10 == 0) t.row();
        }
        t.button(Icon.add, Styles.cleari, () -> pick(filter, bl -> {
            blocks.add(bl);
            changed.run();
        })).size(44f);
    }
}
