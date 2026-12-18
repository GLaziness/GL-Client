package mindustry.client.fallen;

import arc.func.*;
import arc.math.*;
import arc.scene.style.*;
import arc.scene.ui.layout.*;
import arc.util.*;
import mindustry.content.*;
import mindustry.core.GameState.*;
import mindustry.game.*;
import mindustry.gen.*;
import mindustry.type.*;
import mindustry.ui.*;
import mindustry.ui.dialogs.*;
import mindustry.world.*;
import mindustry.world.blocks.storage.*;

import static mindustry.Vars.*;

/** Управление состоянием карты и игрока для тестов в одиночной игре (alt+ЛКМ). */
public class MapControlDialog extends BaseDialog{
    public static MapControlDialog instance;

    /** Тайл, на котором открыли меню: туда спавнятся юниты и ставится ядро. */
    private Tile target;
    private Team spawnTeam = Team.crux;
    private UnitType unitType = UnitTypes.dagger;
    private Block coreType = Blocks.coreShard;
    private int count = 1;

    public static void open(Tile target){
        if(instance == null) instance = new MapControlDialog();
        instance.target = target;
        instance.show();
    }

    public MapControlDialog(){
        super("Управление картой");
        addCloseButton();
        shown(this::rebuild);
    }

    private void rebuild(){
        cont.clear();

        if(net.client()){
            cont.add("[scarlet]Доступно только в одиночной игре").row();
            return;
        }

        cont.pane(main -> {
            main.margin(10f).defaults().left().padTop(4f);

            main.add("[accent]== Время и волны ==").row();
            main.table(t -> {
                t.left().defaults().left().padRight(6f);
                numField(t, "Волна", () -> state.wave, v -> state.wave = Math.max(v, 1));
                numField(t, "До волны (сек)", () -> (int)(state.wavetime / 60f), v -> state.wavetime = Math.max(v, 0) * 60f);
                numField(t, "Время карты (сек)", () -> (int)(state.tick / 60), v -> state.tick = Math.max(v, 0) * 60.0);
            }).row();
            main.table(t -> {
                t.left().defaults().size(200f, 45f).padRight(6f);
                t.button("Следующая волна", Styles.flatt, () -> logic.runWave());
                t.button("Таймер волн", Styles.flatTogglet, () -> state.rules.waveTimer = !state.rules.waveTimer).checked(b -> state.rules.waveTimer);
                t.button("Пауза", Styles.flatTogglet, () -> state.set(state.isPaused() ? State.playing : State.paused)).checked(b -> state.isPaused());
            }).row();

            main.add("[accent]== Игрок ==").row();
            main.add("Команда игрока:").row();
            teamButtons(main, () -> player.team(), team -> {
                player.team(team);
                //юнит старой команды убираем, игрок переродится в ядре новой
                player.clearUnit();
            });
            main.table(t -> {
                t.left().defaults().size(200f, 45f).padRight(6f);
                t.button("Беск. ресурсы", Styles.flatTogglet, () -> state.rules.infiniteResources = !state.rules.infiniteResources).checked(b -> state.rules.infiniteResources);
                t.button("Заполнить ядро", Styles.flatt, () -> {
                    CoreBlock.CoreBuild core = player.team().core();
                    if(core == null) return;
                    for(Item item : content.items()) core.items.set(item, core.storageCapacity);
                });
                t.button("Вылечить юнита", Styles.flatt, () -> {
                    if(!player.dead()) player.unit().heal();
                });
            }).row();

            main.add("[accent]== Спавн (у курсора) ==").row();
            main.add("Команда для спавна:").row();
            teamButtons(main, () -> spawnTeam, team -> spawnTeam = team);

            main.table(t -> {
                t.left();
                int c = 0;
                for(UnitType type : content.units()){
                    if(type.isHidden()) continue;
                    t.button(new TextureRegionDrawable(type.uiIcon), Styles.clearTogglei, 32f, () -> unitType = type)
                        .size(44f).checked(b -> unitType == type).tooltip(type.localizedName);
                    if(++c % 14 == 0) t.row();
                }
            }).row();
            main.table(t -> {
                t.left().defaults().padRight(6f);
                numField(t, "Кол-во", () -> count, v -> count = Mathf.clamp(v, 1, 200));
                t.button("Заспавнить", Styles.flatt, () -> {
                    if(target == null) return;
                    for(int i = 0; i < count; i++){
                        unitType.spawn(spawnTeam, target.worldx() + Mathf.range(tilesize), target.worldy() + Mathf.range(tilesize));
                    }
                }).size(200f, 45f);
                t.button("Убить юнитов команды", Styles.flatt, () -> Groups.unit.each(u -> u.team == spawnTeam && !u.isPlayer(), Unit::kill)).size(250f, 45f);
            }).row();

            main.table(t -> {
                t.left();
                for(Block block : content.blocks()){
                    if(!(block instanceof CoreBlock) || block.isHidden()) continue;
                    t.button(new TextureRegionDrawable(block.uiIcon), Styles.clearTogglei, 32f, () -> coreType = block)
                        .size(44f).checked(b -> coreType == block).tooltip(block.localizedName);
                }
                t.button("Поставить ядро", Styles.flatt, () -> {
                    if(target != null) target.setBlock(coreType, spawnTeam);
                }).size(200f, 45f).padLeft(6f);
            }).row();
        }).grow();
    }

    private static void teamButtons(Table main, Prov<Team> current, Cons<Team> set){
        main.table(t -> {
            t.left();
            for(Team team : Team.baseTeams){
                t.button(b -> b.add(team.coloredName()), Styles.flatTogglet, () -> set.get(team))
                    .size(110f, 40f).checked(b -> current.get() == team).padRight(4f);
            }
        }).row();
    }

    private static void numField(Table t, String name, Intp get, Intc set){
        t.add(name + ":");
        t.field(String.valueOf(get.get()), s -> {
            if(Strings.canParseInt(s)) set.get(Strings.parseInt(s));
        }).width(100f).valid(Strings::canParseInt).update(f -> {
            if(!f.hasKeyboard()) f.setText(String.valueOf(get.get()));
        });
    }
}
