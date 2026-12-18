package mindustry.client.ui;

import arc.func.*;
import arc.input.KeyCode;
import arc.graphics.*;
import arc.scene.style.*;
import arc.scene.ui.*;
import arc.scene.ui.layout.*;
import arc.struct.Seq;
import arc.util.*;
import mindustry.client.fallen.ThroughputTracker;
import mindustry.gen.*;
import mindustry.graphics.*;
import mindustry.type.*;
import mindustry.ui.*;
import mindustry.ui.dialogs.*;
import mindustry.world.blocks.defense.OverdriveProjector;
import mindustry.world.blocks.distribution.*;
import mindustry.world.blocks.power.PowerGenerator;
import mindustry.world.blocks.production.Fracker;
import mindustry.world.blocks.production.Pump;
import mindustry.world.blocks.storage.Unloader;
import mindustry.world.consumers.ConsumePower;
import mindustry.world.meta.BlockStatus;

import static arc.Core.*;

/**
 * Что показывает кнопка эффективности: матрица "тип блока x (процент, значки проблем)".
 * Значения кэшируются в массиве, чтобы не дёргать настройки для каждого блока каждый кадр.
 */
public class EfficiencyFilter{
    /** Типы блоков - строки матрицы. */
    public enum Row{
        factories, generators, drills, pumps, units, other,
        conveyors(true), bridges(true), unloaders(true);

        /** Логистика: процент - пропускная способность, а не работа блока. */
        public final boolean logistics;

        Row(){
            this(false);
        }

        Row(boolean logistics){
            this.logistics = logistics;
        }

        /** К какой строке относится постройка; null - не отображается вовсе. */
        public static @Nullable Row of(Building b){
            if(b.block instanceof Conveyor || b.block instanceof StackConveyor) return conveyors;
            if(b.block instanceof ItemBridge) return bridges;
            if(b.block instanceof Unloader) return unloaders;
            if(b instanceof PowerGenerator.GeneratorBuild) return generators;
            if(b.block.category == Category.units) return units;
            if(b.block.category == Category.crafting) return factories;
            // нефтяная вышка в коде - насос, но по смыслу ближе к бурам
            if(b instanceof Fracker.FrackerBuild) return drills;
            if(b instanceof Pump.PumpBuild) return pumps;
            if(b.block.category == Category.production) return drills;
            if(b instanceof MassDriver.MassDriverBuild || b instanceof OverdriveProjector.OverdriveBuild) return other;
            return null;
        }
    }

    /** Столбцы: процент и значки проблем. */
    public enum Col{
        pct(null, Color.white),
        noInput("cancelSmall", BlockStatus.noInput.color),
        full("uploadSmall", BlockStatus.noOutput.color),
        noPower("powerSmall", Pal.accent),
        disabled("lockSmall", BlockStatus.logicDisable.color);

        /** Значения по умолчанию; свои иконка и цвет настраиваются по ПКМ на заголовке столбца. */
        public final @Nullable String defIcon;
        public final Color defColor;

        private @Nullable TextureRegionDrawable icon;
        private @Nullable Color color;

        Col(@Nullable String defIcon, Color defColor){
            this.defIcon = defIcon;
            this.defColor = defColor;
        }

        /** null только у столбца процентов. */
        public @Nullable TextureRegionDrawable icon(){
            if(icon == null && defIcon != null){
                icon = Icon.icons.get(settings.getString("eff.icon." + name(), defIcon));
                if(icon == null) icon = Icon.icons.get(defIcon); // иконку из настроек могли убрать из игры
            }
            return icon;
        }

        public Color color(){
            if(color == null){
                try{
                    color = Color.valueOf(settings.getString("eff.color." + name(), defColor.toString()));
                }catch(Throwable e){
                    color = defColor.cpy();
                }
            }
            return color;
        }

        void setIcon(String name){
            settings.put("eff.icon." + name(), name);
            icon = null;
        }

        void setColor(Color value){
            settings.put("eff.color." + name(), value.toString());
            color = null;
        }

        void reset(){
            settings.remove("eff.icon." + name());
            settings.remove("eff.color." + name());
            icon = null;
            color = null;
        }
    }

    private static final Row[] rows = Row.values();
    private static final Col[] cols = Col.values();
    private static final boolean[][] on = new boolean[rows.length][cols.length];
    private static boolean loaded;

    private static String key(Row r, Col c){
        return "eff." + r.name() + "." + c.name();
    }

    /** У логистики не бывает "нет ресурсов" и "нет энергии"; её затор показывается как "заполнено и остановлено". */
    public static boolean applicable(Row r, Col c){
        return !r.logistics || c == Col.pct || c == Col.full || c == Col.disabled;
    }

    public static boolean on(Row r, Col c){
        if(!loaded){
            loaded = true;
            for(Row row : rows){
                for(Col col : cols){
                    // по умолчанию: проценты у производства, значки везде
                    boolean def = col != Col.pct || !row.logistics;
                    on[row.ordinal()][col.ordinal()] = applicable(row, col) && settings.getBool(key(row, col), def);
                }
            }
        }
        return on[r.ordinal()][c.ordinal()];
    }

    private static void set(Row r, Col c, boolean value){
        if(!applicable(r, c)) return;
        on(r, c); // загрузить остальное, если ещё не
        on[r.ordinal()][c.ordinal()] = value;
        settings.put(key(r, c), value);
    }

    /** Нужны ли замеры пропускной способности: проценты или заторы хоть у одной строки логистики. */
    public static boolean logisticsNeeded(){
        for(Row r : rows){
            if(r.logistics && (on(r, Col.pct) || on(r, Col.full))) return true;
        }
        return false;
    }

    /** Почему блок работает не в полную силу; null - всё в порядке. */
    public static @Nullable Col problem(Building b, Row row){
        if(!b.enabled) return Col.disabled;
        if(row.logistics) return ThroughputTracker.jammed(b) ? Col.full : null;
        if(!b.shouldConsume()) return Col.full; // выход забит или делать нечего
        ConsumePower cp = b.block.consPower;
        if(cp != null && !cp.buffered && b.power != null && b.power.status < 0.99f) return Col.noPower;
        if(b.efficiency <= 0f || !b.productionValid()) return Col.noInput;
        return null;
    }

    // ------------------------- Диалог -------------------------

    private static final float cell = 44f;

    public static void show(){
        BaseDialog dialog = new BaseDialog(tip("eff.title"));
        dialog.addCloseButton();
        Runnable[] rebuild = {null};
        rebuild[0] = () -> {
            dialog.cont.clear();
            dialog.cont.defaults().left();
            buildMatrix(dialog.cont, rebuild[0]);
            slider(dialog.cont, "eff-min", 0, 0, 100);
            slider(dialog.cont, "eff-max", 100, 0, 100);
            slider(dialog.cont, "eff-window", 10, 1, 60);
            slider(dialog.cont, "eff-iconpos", 0, 0, 4);
            dialog.cont.add("[lightgray]" + tip("eff.hint")).wrap().width(520f).padTop(10f).row();
        };
        rebuild[0].run();
        dialog.show();
    }

    private static void buildMatrix(Table t, Runnable rebuild){
        t.table(grid -> {
            grid.defaults().pad(3f);

            // угол: всё включить, если хоть что-то выключено, иначе всё выключить
            grid.button(tip("eff.all"), Styles.flatt, () -> {
                boolean value = !allOn(r -> true, c -> true);
                for(Row r : rows) for(Col c : cols) set(r, c, value);
                rebuild.run();
            }).width(200f).height(cell).color(Color.acid);

            for(Col c : cols){
                Runnable toggle = () -> {
                    boolean value = !allOn(r -> true, cc -> cc == c);
                    for(Row r : rows) set(r, c, value);
                    rebuild.run();
                };
                if(c.icon() == null){
                    grid.button("%", Styles.flatt, toggle).size(cell).tooltip(tip("eff.col." + c.name()));
                }else{
                    ImageButton b = grid.button(c.icon(), Styles.flati, 24f, toggle).size(cell).tooltip(tip("eff.col." + c.name()) + " " + tip("eff.custom.hint")).get();
                    b.getImage().setColor(c.color());
                    b.clicked(KeyCode.mouseRight, () -> showIconSettings(c, rebuild));
                }
            }
            grid.row();

            for(Row r : rows){
                grid.button(tip("eff.row." + r.name()), Styles.flatt, () -> {
                    boolean value = !allOn(rr -> rr == r, c -> true);
                    for(Col c : cols) set(r, c, value);
                    rebuild.run();
                }).width(200f).height(cell).get().getLabel().setAlignment(Align.left);

                for(Col c : cols){
                    if(applicable(r, c)){
                        grid.check("", on(r, c), b -> set(r, c, b)).size(cell);
                    }else{
                        grid.add().size(cell);
                    }
                }
                grid.row();
            }
        }).padBottom(8f).row();
    }

    /** ПКМ по значку столбца: своя иконка из всех маленьких иконок игры и свой цвет из палитры. */
    private static void showIconSettings(Col c, Runnable onChange){
        BaseDialog dialog = new BaseDialog(tip("eff.col." + c.name()));
        dialog.addCloseButton();

        Seq<String> names = new Seq<>();
        for(String name : Icon.icons.keys()){
            if(name.endsWith("Small")) names.add(name);
        }
        names.sort();

        Runnable[] rebuild = {null};
        Runnable changed = () -> {
            onChange.run();
            rebuild[0].run();
        };
        rebuild[0] = () -> {
            dialog.cont.clear();
            dialog.cont.table(top -> {
                top.image(c.icon()).size(48f).padRight(12f).get().setColor(c.color());
                top.button(tip("eff.custom.color"), Icon.pencil, () -> mindustry.Vars.ui.picker.show(c.color().cpy(), false, col -> {
                    c.setColor(col);
                    changed.run();
                })).size(200f, 48f);
                top.button(tip("eff.custom.reset"), Icon.refresh, () -> {
                    c.reset();
                    changed.run();
                }).size(200f, 48f).padLeft(8f);
            }).row();

            dialog.cont.pane(grid -> {
                int i = 0;
                for(String name : names){
                    TextureRegionDrawable icon = Icon.icons.get(name);
                    ImageButton b = grid.button(icon, Styles.clearNoneTogglei, 24f, () -> {
                        c.setIcon(name);
                        changed.run();
                    }).size(40f).tooltip(name.substring(0, name.length() - "Small".length())).get();
                    b.setChecked(icon == c.icon());
                    b.getImage().setColor(c.color());
                    if(++i % 12 == 0) grid.row();
                }
            }).height(360f).padTop(10f);
        };
        rebuild[0].run();
        dialog.show();
    }

    private static boolean allOn(Boolf<Row> rowFilter, Boolf<Col> colFilter){
        for(Row r : rows){
            for(Col c : cols){
                if(rowFilter.get(r) && colFilter.get(c) && applicable(r, c) && !on(r, c)) return false;
            }
        }
        return true;
    }

    private static void slider(Table t, String setting, int def, int min, int max){
        // у верхнего порога 100 - "без ограничения", иначе пропали бы разогнанные ускорителем блоки
        Func<Integer, String> text = v -> setting.equals("eff-max") && v >= 100 ? tip("eff-max.none")
            : setting.equals("eff-iconpos") ? bundle.format("client.fdpanel." + setting, tip("eff-iconpos." + v))
            : bundle.format("client.fdpanel." + setting, v);
        Label label = new Label(text.get(settings.getInt(setting, def)));
        Slider slider = new Slider(min, max, 1, false);
        slider.setValue(settings.getInt(setting, def));
        slider.moved(v -> {
            settings.put(setting, (int)v);
            label.setText(text.get((int)v));
        });
        t.table(row -> {
            row.add(label).width(280f).left();
            row.add(slider).width(240f);
        }).row();
    }

    private static String tip(String key){
        return bundle.get("client.fdpanel." + key);
    }
}
