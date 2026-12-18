package mindustry.client.fallen.miners;

import arc.Core;
import arc.func.Cons;
import arc.scene.ui.layout.Table;
import arc.struct.Seq;
import mindustry.type.Item;
import mindustry.ui.Styles;

/**
 * Таблица "кто что копает прямо сейчас" - отдельный узел HUD справа от CoreItemsDisplay.
 *
 * Строки - типы юнитов (в порядке hudOrder), колонки - только те руды, которые сейчас
 * кто-то реально копает, и в конце (если есть) "+N" без назначенной руды (ассист/mineAuto).
 */
public class MiningHudTable extends Table{
    private static final int MINER_POLL = 30;
    private static final float ICON = 20f;

    private final Seq<MinersFDAI.MiningRow> rows = new Seq<>();
    private final Seq<Item> activeItems = new Seq<>();
    private int sig = -1;
    private int tick = 0;
    private boolean hasBg = false;

    public MiningHudTable(){
        left();
        update(() -> {
            if(++tick % MINER_POLL != 0) return;
            rebuildRows();
        });
    }

    public void reset(){
        sig = -1;
        clear();
        setBg(false);
    }

    private void setBg(boolean on){
        if(on == hasBg) return;
        hasBg = on;
        background(on ? Styles.black6 : null);
        margin(on ? 6f : 0f);
    }

    private void rebuildRows(){
        MinersFDAI.miningSnapshot(rows);

        int s = 0;
        for(MinersFDAI.MiningRow row : rows){
            s = s * 31 + row.type.id;
            s = s * 31 + row.total;
            s = s * 31 + row.noOre;
            for(Item item : MinersFDAI.MINE_ITEMS) s = s * 31 + row.mined(item);
        }
        if(s == sig) return;
        sig = s;

        clear();
        setBg(!rows.isEmpty());
        if(rows.isEmpty()) return;

        // Показываем в шапке только те руды, которые сейчас копает хотя бы 1 юнит.
        activeItems.clear();
        boolean anyNoOre = false;
        for(Item item : MinersFDAI.MINE_ITEMS){
            for(MinersFDAI.MiningRow row : rows){
                if(row.mined(item) > 0){
                    activeItems.add(item);
                    break;
                }
            }
        }
        for(MinersFDAI.MiningRow row : rows){
            if(row.noOre > 0){
                anyNoOre = true;
                break;
            }
        }

        // Шапка с иконками активных руд
        if(!activeItems.isEmpty()){
            add().colspan(2);
            for(Item item : activeItems){
                image(item.uiIcon).size(ICON).center().padLeft(4f).padRight(4f).padBottom(2f).tooltip(item.localizedName);
            }
            if(anyNoOre) add();
            row();
        }

        // Строки по типам юнитов
        for(MinersFDAI.MiningRow row : rows){
            image(row.type.uiIcon).size(ICON).padRight(3f).left().tooltip(row.type.localizedName);
            label(() -> "[lightgray]" + row.total + "[]").minWidth(24f).right().padRight(8f).tooltip(row.type.localizedName);

            for(Item item : activeItems){
                int units = row.mined(item);
                if(units <= 0){
                    add("[darkgray]-[]").center().padLeft(4f).padRight(4f);
                }else{
                    Cons<Table> tip = t -> t.background(Styles.black6).margin(4f)
                            .label(() -> Core.bundle.format("client.fdmami.hud.miners", item.localizedName, units))
                            .style(Styles.outlineLabel);

                    label(() -> String.valueOf(units)).minWidth(24f).right().padLeft(4f).padRight(4f).tooltip(tip);
                }
            }

            if(anyNoOre){
                if(row.noOre > 0){
                    Cons<Table> tip = t -> t.background(Styles.black6).margin(4f)
                            .label(() -> Core.bundle.get("client.fdmami.hud.noOre"))
                            .style(Styles.outlineLabel);

                    label(() -> "[lightgray]+" + row.noOre + "[]").minWidth(26f).right().padLeft(6f).tooltip(tip);
                }else{
                    add();
                }
            }

            row();
        }
    }
}