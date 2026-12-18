package mindustry.client.fallen.wavegen;

import arc.*;
import arc.func.*;
import arc.graphics.*;
import arc.math.*;
import arc.math.geom.*;
import arc.scene.style.*;
import arc.scene.ui.*;
import arc.scene.ui.layout.*;
import arc.struct.*;
import arc.util.*;
import mindustry.game.*;
import mindustry.gen.*;
import mindustry.graphics.*;
import mindustry.io.*;
import mindustry.type.*;
import mindustry.ui.*;
import mindustry.ui.dialogs.*;

import static mindustry.Vars.*;

/** Диалог генератора волн: настройки слева, график/таблица/предупреждения/группы справа. */
public class WaveGenDialog extends BaseDialog{
    static final String[] tabs = {"main", "curve", "interval", "units", "tiers", "mix", "bosses", "specials", "shields", "extra", "spawns", "limits"};
    static WaveGenDialog instance;

    WaveGenSettings s = WaveGenSettings.load();
    /** Имя карты в редакторе: по нему запоминаются настройки. */
    String mapName = "";
    /** false после «Забыть настройки карты» — до следующего открытия сохраняются только общие. */
    boolean remember = true;
    MapAnalysis map;
    /** Волны карты на момент открытия. */
    Seq<SpawnGroup> mapGroups = new Seq<>();
    /** Наши группы (включая заблокированные). */
    Seq<SpawnGroup> generated = new Seq<>();
    Seq<SpawnGroup> locked = new Seq<>();
    Cons<Seq<SpawnGroup>> applier;
    WaveReport report;
    @Nullable WaveGenerator lastGen;
    boolean dirty;
    int tab, selectedSpawn;

    Table settings = new Table(), info = new Table();
    PressureGraph graph = new PressureGraph();

    public static void open(Seq<SpawnGroup> current, Cons<Seq<SpawnGroup>> apply){
        if(instance == null) instance = new WaveGenDialog();
        instance.show(current, apply);
    }

    public WaveGenDialog(){
        super("@wavegen.title");
        //непрозрачный фон: под диалогом открыт редактор волн
        setBackground(Styles.black);
        hidden(() -> s.saveFor(remember ? mapName : ""));
        update(() -> {
            if(dirty){
                dirty = false;
                regenerate();
            }
        });

        addCloseButton();
        buttons.button("@wavegen.generate", Icon.refresh, this::regenerate).size(210f, 64f);
        buttons.button("@wavegen.reroll", Icon.redo, () -> {
            s.seed = new Rand().nextLong() & 0xffffffffL;
            rebuildSettings();
            regenerate();
        }).size(210f, 64f);
        buttons.button("@wavegen.apply", Icon.ok, () -> {
            s.saveFor(remember ? mapName : "");
            applier.get(JsonIO.copy(resultGroups()));
            hide();
        }).size(210f, 64f);
        buttons.button("@wavegen.export", Icon.export, () -> FileChooser.export("waves", "json", file -> {
            file.writeString(maps.writeWaves(resultGroups()));
            ui.showInfoFade("@wavegen.exported");
        })).size(180f, 64f);
        buttons.button("@wavegen.import", Icon.download, () -> FileChooser.open("json").submit(file -> importWaves(file.readString()))).size(180f, 64f);
        buttons.button("@wavegen.copy", Icon.copy, () -> {
            Core.app.setClipboardText(maps.writeWaves(resultGroups()));
            ui.showInfoFade("@waves.copied");
        }).size(180f, 64f);
    }

    void show(Seq<SpawnGroup> current, Cons<Seq<SpawnGroup>> apply){
        applier = apply;
        mapGroups = JsonIO.copy(current == null ? new Seq<>() : current);
        if(mapGroups == null) mapGroups = new Seq<>();
        map = MapAnalysis.fromWorld();
        mapName = editor.tags.get("name", "");
        s = WaveGenSettings.loadFor(mapName);
        remember = true;
        generated.clear();
        locked.clear();

        cont.clear();
        cont.table(left -> {
            left.table(t -> {
                t.defaults().size(112f, 40f).pad(1f);
                for(int i = 0; i < tabs.length; i++){
                    int idx = i;
                    t.button("@wavegen.tab." + tabs[i], Styles.flatTogglet, () -> {
                        tab = idx;
                        rebuildSettings();
                    }).checked(b -> tab == idx);
                    if(i % 4 == 3) t.row();
                }
            }).row();
            left.button("@wavegen.resetall", Icon.trash, Styles.cleart, this::resetAll).growX().height(40f).padTop(4f).row();
            left.pane(Styles.smallPane, settings).grow().padTop(6f).scrollX(false);
        }).width(470f).growY().padRight(8f);

        cont.table(right -> {
            right.add(graph).growX().height(300f).row();
            right.pane(Styles.smallPane, info).grow().padTop(6f).scrollX(false);
        }).grow();

        rebuildSettings();
        regenerate();
        show();
    }

    Seq<SpawnGroup> fixed(){
        Seq<SpawnGroup> out = new Seq<>();
        if(s.append) out.addAll(mapGroups);
        out.addAll(locked);
        return out;
    }

    Seq<SpawnGroup> resultGroups(){
        Seq<SpawnGroup> out = new Seq<>();
        if(s.append) out.addAll(mapGroups);
        out.addAll(generated);
        return out;
    }

    void regenerate(){
        WaveGenerator gen = new WaveGenerator(s, map);
        Seq<SpawnGroup> fresh = gen.generate(fixed());
        generated = new Seq<>(locked).addAll(fresh);
        lastGen = gen;
        refreshReport();
    }

    void refreshReport(){
        report = new WaveReport(s, map, new WaveGenerator(s, map).mapClass(), resultGroups(), mapGroups);
        if(lastGen != null){
            if(lastGen.bossesPlaced < lastGen.bossesWanted){
                report.warnings.add(new WaveReport.Warning("wavegen.warn.bosses", lastGen.bossesPlaced, lastGen.bossesWanted,
                    lastGen.lastBoss < 0 ? "-" : WaveReport.time(lastGen.lastBoss)));
            }
            if(lastGen.specialsPlaced < lastGen.specialsWanted){
                report.warnings.add(new WaveReport.Warning("wavegen.warn.specials", lastGen.specialsPlaced, lastGen.specialsWanted));
            }
        }
        graph.set(report, s.untilMinute);
        rebuildInfo();
    }

    void importWaves(String text){
        try{
            Seq<SpawnGroup> groups = maps.readWaves(text);
            locked = new Seq<>(groups);
            generated = new Seq<>(groups);
            lastGen = null;
            refreshReport();
            ui.showInfoFade("@wavegen.imported");
        }catch(Throwable e){
            Log.err(e);
            ui.showErrorMessage("@waves.invalid");
        }
    }

    void changed(){
        dirty = true;
    }

    // ---------------- правая часть

    void rebuildInfo(){
        info.clear();
        info.top().left().defaults().left();

        info.table(l -> {
            l.left();
            legend(l, PressureGraph.targetColor, "@wavegen.graph.target");
            legend(l, PressureGraph.resultColor, "@wavegen.graph.result");
            legend(l, PressureGraph.mapColor, "@wavegen.graph.map");
            l.add(Core.bundle.get("wavegen.graph.hint")).color(Color.gray).padLeft(10f);
        }).padBottom(6f).row();

        info.table(Tex.pane, t -> {
            t.defaults().pad(2f, 6f, 2f, 6f).right();
            String[] cols = {"time", "wave", "weight", "pressure", "target", "units", "alive", "deviation"};
            for(String c : cols) t.add("@wavegen.col." + c).color(Pal.accent);
            t.row();
            for(WaveMetrics.Point p : report.points){
                t.add(WaveReport.time(p.minute) + (map.waitEnemies ? "+" : ""));
                if(p.wave == 0){
                    t.add("-");
                    t.row();
                    continue;
                }
                t.add("" + p.wave);
                t.add(num(p.weight));
                t.add(num(p.pressure));
                t.add(num(p.target)).color(Color.lightGray);
                t.add("" + p.units).color(p.units > s.maxUnitsWave ? Color.scarlet : Color.white);
                t.add("" + p.alive).color(p.alive > s.maxAlive ? Color.scarlet : Color.white);
                float d = p.deviation;
                t.add((d >= 0 ? "+" : "") + Math.round(d * 100) + "%").color(Math.abs(d) > s.deviationWarn ? Color.scarlet : Math.abs(d) > s.deviationWarn / 2f ? Color.orange : Pal.heal);
                t.row();
            }
        }).growX().row();

        info.table(w -> {
            w.left().defaults().left().padTop(2f);
            if(report.warnings.isEmpty()){
                w.add("@wavegen.warn.none").color(Pal.heal);
            }else{
                for(WaveReport.Warning warn : report.warnings){
                    w.add("[scarlet]⚠ []" + Core.bundle.format(warn.key, warn.args)).wrap().width(620f).row();
                }
            }
        }).growX().padTop(6f).padBottom(6f).row();

        int ours = generated.size - locked.size;
        info.add(Core.bundle.format("wavegen.groups", resultGroups().size, ours, locked.size, s.append ? mapGroups.size : 0)).color(Pal.accent).padBottom(4f).row();

        Seq<SpawnGroup> list = generated.copy().sort(g -> g.begin);
        info.table(t -> {
            t.left().defaults().left().pad(1f, 4f, 1f, 4f);
            //заголовки столбцов (подсказка при наведении)
            String[] cols = {"lock", "", "unit", "waves", "spacing", "count", "shield", "effect", "payload", "spawn"};
            for(String c : cols){
                if(c.isEmpty()){
                    t.add();
                    continue;
                }
                t.add("@wavegen.gcol." + c).color(Pal.accent).tooltip("@wavegen.gcol." + c + ".tip");
            }
            t.row();
            for(SpawnGroup g : list){
                boolean isLocked = locked.contains(g, true);
                t.button(isLocked ? Icon.lock : Icon.lockOpen, Styles.emptyi, () -> {
                    if(locked.contains(g, true)) locked.remove(g, true);
                    else locked.add(g);
                    rebuildInfo();
                }).size(36f).tooltip("@wavegen.lock");
                t.image(g.type.uiIcon).size(28f).scaling(Scaling.fit);
                t.add(g.type.localizedName).width(100f).ellipsis(true).color(isLocked ? Pal.accent : Color.white);
                t.add((g.begin + 1) + (g.end == g.begin ? "" : "–" + (g.end >= SpawnGroup.never - 1 ? "..." : (g.end + 1) + ""))).width(115f);
                t.add(g.spacing > 1 ? "/" + g.spacing : "").width(30f).color(Color.lightGray);
                t.add(g.unitAmount + (g.max > g.unitAmount ? ".." + g.max : "")).width(70f);
                //щит на первой и последней волне группы (в пределах расчёта) и во сколько раз он больше HP к концу
                float shEnd = g.getShield(Math.max(Math.min(g.end, report.result.size() - 1), g.begin));
                t.add(g.shields > 0 || shEnd > 0 ? Iconc.defense + num(g.shields) + (Math.abs(shEnd - g.shields) >= 1f ? ".." + num(shEnd) : "") +
                    " [lightgray]×" + Strings.autoFixed(shEnd / g.type.health, 1) : "").width(190f).color(Pal.accent)
                    .tooltip(Core.bundle.format("wavegen.shield.tip", num(g.shields), num(g.shieldScaling), num(shEnd)));
                if(g.effect != null) t.image(g.effect.uiIcon).size(24f).tooltip(g.effect.localizedName);
                else t.add().size(24f);
                if(g.payloads != null && g.payloads.any()) t.image(g.payloads.first().uiIcon).size(24f).tooltip("x" + g.payloads.size);
                else t.add().size(24f);
                t.add(g.spawn != -1 ? Point2.x(g.spawn) + ", " + Point2.y(g.spawn) : Core.bundle.get("wavegen.gcol.allspawns")).color(Color.lightGray);
                t.row();
            }
        }).growX();
    }

    void legend(Table t, Color color, String text){
        t.image(Tex.whiteui).color(color).size(14f, 4f).padRight(4f);
        t.add(text).padRight(10f);
    }

    // ---------------- настройки

    void rebuildSettings(){
        settings.clear();
        settings.top().left().margin(6f).defaults().left().growX();
        switch(tabs[tab]){
            case "main" -> tabMain(settings);
            case "curve" -> tabCurve(settings);
            case "interval" -> tabInterval(settings);
            case "units" -> tabUnits(settings);
            case "tiers" -> tabTiers(settings);
            case "mix" -> tabMix(settings);
            case "bosses" -> tabBosses(settings);
            case "specials" -> tabSpecials(settings);
            case "shields" -> tabShields(settings);
            case "extra" -> tabExtra(settings);
            case "spawns" -> tabSpawns(settings);
            case "limits" -> tabLimits(settings);
        }
    }

    void tabMain(Table t){
        header(t, "wavegen.profile");
        if(WaveGenSettings.mapKey(mapName) == null){
            t.add("@wavegen.profile.noname").color(Color.orange).wrap().width(430f).row();
        }else{
            t.add(Core.bundle.format(!remember ? "wavegen.profile.forgotten" : WaveGenSettings.hasMap(mapName) ? "wavegen.profile.saved" : "wavegen.profile.new", mapName)).color(Color.lightGray).wrap().width(430f).row();
            if(WaveGenSettings.hasMap(mapName)){
                t.button("@wavegen.profile.forget", Icon.trash, Styles.cleart, () -> ui.showConfirm("@confirm", Core.bundle.format("wavegen.profile.forget.confirm", mapName), () -> {
                    WaveGenSettings.forgetMap(mapName);
                    remember = false;
                    rebuildSettings();
                })).height(40f).row();
            }
        }

        header(t, "wavegen.map");
        t.table(Tex.pane, m -> {
            m.left().defaults().left();
            m.add(Core.bundle.format("wavegen.map.info", map.spawns.size, map.width, map.height, map.openTiles,
                map.waterSpawns.size + "/" + map.spawns.size, Strings.autoFixed(map.waveSpacing, 1), Strings.autoFixed(map.firstWave(), 1),
                Core.bundle.get(map.waitEnemies ? "yes" : "no"), Core.bundle.get(map.airUseSpawns ? "yes" : "no"))).wrap().width(420f);
        }).row();

        header(t, "wavegen.class");
        t.table(c -> {
            c.defaults().size(104f, 44f).pad(1f);
            for(int i = -1; i < 3; i++){
                int idx = i;
                String name = i < 0 ? Core.bundle.format("wavegen.class.auto", Core.bundle.get("wavegen.class." + map.autoClass())) : Core.bundle.get("wavegen.class." + i);
                c.button(name, Styles.flatTogglet, () -> {
                    s.mapClass = idx;
                    changed();
                }).checked(b -> s.mapClass == idx).with(b -> b.getLabel().setWrap(true));
            }
        }).row();

        header(t, "wavegen.mode");
        t.table(c -> {
            c.defaults().size(208f, 44f).pad(1f);
            c.button("@wavegen.mode.replace", Styles.flatTogglet, () -> {
                s.append = false;
                changed();
            }).checked(b -> !s.append);
            c.button("@wavegen.mode.append", Styles.flatTogglet, () -> {
                s.append = true;
                changed();
            }).checked(b -> s.append);
        }).row();
        hint(t, "wavegen.mode.hint");

        header(t, "wavegen.seed");
        t.table(c -> {
            c.field(s.seed + "", TextField.TextFieldFilter.digitsOnly, v -> {
                s.seed = Strings.parseLong(v, s.seed);
                changed();
            }).width(260f);
            c.button(Icon.redo, Styles.cleari, () -> {
                s.seed = new Rand().nextLong() & 0xffffffffL;
                rebuildSettings();
                changed();
            }).size(44f).padLeft(6f).tooltip("@wavegen.reroll");
        }).row();

        slider(t, "wavegen.until", 60, 300, 5, () -> s.untilMinute, v -> s.untilMinute = v, WaveReport::time);
    }

    void resetAll(){
        ui.showConfirm("@confirm", "@wavegen.resetall.confirm", () -> {
            s = new WaveGenSettings();
            locked.clear();
            s.saveFor(remember ? mapName : "");
            rebuildSettings();
            changed();
        });
    }

    void tabCurve(Table t){
        header(t, "wavegen.curve");
        hint(t, "wavegen.curve.hint");
        t.table(c -> {
            c.left().defaults().left().pad(2f);
            for(int i = 0; i < s.curve.length; i++){
                int idx = i;
                String phase = Core.bundle.has("wavegen.phase." + i) ? Core.bundle.get("wavegen.phase." + i) : "";
                c.add(WaveReport.time(WaveGenSettings.curveMinutes[i])).width(50f);
                c.field(num(s.curve[i]), v -> {
                    float f = parseNum(v);
                    if(f > 0){
                        s.curve[idx] = f;
                        changed();
                    }
                }).width(140f);
                c.add(phase).color(Color.lightGray).padLeft(8f);
                c.row();
            }
        }).row();
        slider(t, "wavegen.curve.medium", 0.05f, 2f, 0.05f, () -> s.mediumMul, v -> s.mediumMul = v, WaveGenDialog::mul);
        slider(t, "wavegen.curve.small", 0.05f, 2f, 0.05f, () -> s.smallMul, v -> s.smallMul = v, WaveGenDialog::mul);
        check(t, "wavegen.curve.geometric", () -> s.geometric, v -> s.geometric = v);
        t.button("@wavegen.curve.reset", Icon.refresh, Styles.cleart, () -> {
            WaveGenSettings def = new WaveGenSettings();
            s.curve = def.curve;
            s.mediumMul = def.mediumMul;
            s.smallMul = def.smallMul;
            rebuildSettings();
            changed();
        }).height(44f).padTop(8f).row();
    }

    void tabInterval(Table t){
        header(t, "wavegen.interval");
        hint(t, "wavegen.interval.hint");
        check(t, "wavegen.interval.use", () -> s.useSchedule, v -> {
            s.useSchedule = v;
            rebuildSettings();
        });
        t.table(c -> {
            c.left();
            c.add(Core.bundle.format("wavegen.interval.base", Strings.autoFixed(map.waveSpacing, 1))).padRight(6f);
            c.field(s.baseSpacing > 0 ? Strings.autoFixed(s.baseSpacing, 1) : "", v -> {
                s.baseSpacing = v.isEmpty() ? -1 : Math.max(Strings.parseFloat(v, -1), -1);
                changed();
            }).width(100f).get().setMessageText(Strings.autoFixed(map.waveSpacing, 1));
        }).padTop(4f).row();

        if(s.useSchedule){
            t.table(c -> {
                c.left().defaults().left().pad(2f);
                c.add("@wavegen.interval.minute").color(Pal.accent);
                c.add("@wavegen.interval.seconds").color(Pal.accent);
                c.row();
                for(int i = 0; i < s.scheduleMinutes.length; i++){
                    int idx = i;
                    c.field(Strings.autoFixed(s.scheduleMinutes[i], 1), v -> {
                        s.scheduleMinutes[idx] = Math.max(Strings.parseFloat(v, s.scheduleMinutes[idx]), 0);
                        changed();
                    }).width(100f);
                    c.field(s.scheduleSeconds[i] < 0 ? "" : Strings.autoFixed(s.scheduleSeconds[i], 1), v -> {
                        s.scheduleSeconds[idx] = v.isEmpty() ? -1 : Math.max(Strings.parseFloat(v, -1), 1);
                        changed();
                    }).width(100f).get().setMessageText(Core.bundle.get("wavegen.interval.basemark"));
                    c.button(Icon.cancel, Styles.emptyi, () -> {
                        s.scheduleMinutes = remove(s.scheduleMinutes, idx);
                        s.scheduleSeconds = remove(s.scheduleSeconds, idx);
                        rebuildSettings();
                        changed();
                    }).size(36f);
                    c.row();
                }
            }).padTop(6f).row();
            t.table(c -> {
                c.defaults().height(44f).pad(1f);
                c.button("@wavegen.interval.add", Icon.add, Styles.cleart, () -> {
                    int n = s.scheduleMinutes.length;
                    float last = n > 0 ? s.scheduleMinutes[n - 1] : 0;
                    s.scheduleMinutes = append(s.scheduleMinutes, last + 30);
                    s.scheduleSeconds = append(s.scheduleSeconds, n > 0 ? s.scheduleSeconds[n - 1] : -1);
                    rebuildSettings();
                    changed();
                }).width(200f);
                c.button("@wavegen.interval.reset", Icon.refresh, Styles.cleart, () -> {
                    WaveGenSettings def = new WaveGenSettings();
                    s.scheduleMinutes = def.scheduleMinutes;
                    s.scheduleSeconds = def.scheduleSeconds;
                    rebuildSettings();
                    changed();
                }).width(200f);
            }).row();
            hint(t, "wavegen.interval.order");
        }

        //превью: интервал в контрольных точках
        WaveTimeline tl = new WaveTimeline(s, map);
        StringBuilder sb = new StringBuilder();
        for(int m = 0; m <= 210; m += 30){
            sb.append(WaveReport.time(m)).append(" — ").append(Strings.autoFixed(tl.interval(m * 60f), 1)).append(Core.bundle.get("wavegen.sec"));
            int w = tl.waveAt(m);
            if(w < tl.size()) sb.append("  (#").append(w + 1).append(")");
            sb.append("\n");
        }
        t.add(sb.toString()).color(Color.lightGray).padTop(8f).row();
    }

    void tabUnits(Table t){
        header(t, "wavegen.units");
        hint(t, "wavegen.units.hint");
        check(t, "wavegen.units.erekir", () -> s.erekir, v -> {
            s.erekir = v;
            rebuildSettings();
        });
        WaveGenerator.Tree[] trees = WaveGenerator.trees();
        for(int i = 0; i < trees.length; i++){
            WaveGenerator.Tree tree = trees[i];
            if(tree.erekir && !s.erekir) continue;
            int idx = i;
            t.table(Tex.pane, c -> {
                c.left().defaults().left();
                c.table(top -> {
                    top.left();
                    top.check(Core.bundle.get("wavegen.tree." + tree.id), s.treeEnabled[idx], v -> {
                        s.treeEnabled[idx] = v;
                        changed();
                    }).left().growX();
                    if(tree.category == WaveGenerator.naval && !map.water) top.add("@wavegen.units.nowater").color(Color.orange);
                }).growX().row();
                c.table(icons -> {
                    icons.left();
                    for(UnitType u : tree.units){
                        ImageButton b = icons.button(new TextureRegionDrawable(u.uiIcon), Styles.clearTogglei, 32f, () -> {
                            s.setUnitDisabled(u.name, !s.unitDisabled(u.name));
                            changed();
                        }).size(44f).checked(bt -> !s.unitDisabled(u.name)).tooltip(u.localizedName).get();
                        b.update(() -> b.getImage().setColor(s.unitDisabled(u.name) ? Color.darkGray : Color.white));
                    }
                }).row();
                sliderRow(c, "wavegen.units.weight", 0f, 3f, 0.1f, () -> s.treeWeight[idx], v -> s.treeWeight[idx] = v, WaveGenDialog::mul);
            }).padTop(4f).row();
        }
    }

    void tabTiers(Table t){
        header(t, "wavegen.tiers");
        hint(t, "wavegen.tiers.hint");
        for(int i = 0; i < 5; i++){
            int idx = i;
            slider(t, Core.bundle.format("wavegen.tiers.unlock", i + 1), 0, 240, 5, () -> s.tierUnlock[idx], v -> s.tierUnlock[idx] = v, WaveReport::time);
        }
        slider(t, "wavegen.tiers.ramp", 0, 60, 1, () -> s.tierRamp, v -> s.tierRamp = v, WaveGenDialog::minutes);
    }

    void tabMix(Table t){
        header(t, "wavegen.swarm");
        hint(t, "wavegen.swarm.hint");
        slider(t, "wavegen.swarm.units", 0.05f, 0.95f, 0.05f, () -> s.swarmUnits, v -> s.swarmUnits = v, WaveGenDialog::pct);
        for(int i = 0; i < WaveGenSettings.phases; i++){
            int idx = i;
            t.add(phaseName(i)).color(Pal.accent).padTop(6f).row();
            slider(t, "wavegen.swarm.share", 0, 0.8f, 0.05f, () -> s.swarmShare[idx], v -> s.swarmShare[idx] = v, WaveGenDialog::pct);
            slider(t, "wavegen.swarm.min", 0, 300, 5, () -> s.swarmMin[idx], v -> s.swarmMin[idx] = (int)v, v -> (int)(float)v + "");
            slider(t, "wavegen.swarm.tier", 1, 5, 1, () -> s.swarmTier[idx], v -> s.swarmTier[idx] = (int)v, v -> "T" + (int)(float)v);
        }

        header(t, "wavegen.mix");
        hint(t, "wavegen.mix.hint");
        check(t, "wavegen.mix.aironly", () -> s.airOnly, v -> {
            s.airOnly = v;
            rebuildSettings();
        });
        if(s.airOnly) return;
        for(int i = 0; i < WaveGenSettings.phases; i++){
            int idx = i;
            t.add(phaseName(i)).color(Pal.accent).padTop(6f).row();
            slider(t, "wavegen.mix.air", 0, 1, 0.05f, () -> s.airShare[idx], v -> s.airShare[idx] = v, WaveGenDialog::pct);
            slider(t, "wavegen.mix.naval", 0, 1, 0.05f, () -> s.navalShare[idx], v -> s.navalShare[idx] = v, WaveGenDialog::pct);
        }
        if(!map.water) hint(t, "wavegen.units.nowater");
    }

    /** «0:30–1:00  отстройка» */
    static String phaseName(int i){
        return WaveReport.time(i * 30) + (i < WaveGenSettings.phases - 1 ? "–" + WaveReport.time(i * 30 + 30) : "+") + "  " +
            (Core.bundle.has("wavegen.phase." + i) ? Core.bundle.get("wavegen.phase." + i) : "");
    }

    void tabBosses(Table t){
        header(t, "wavegen.bosses");
        check(t, "wavegen.bosses.enabled", () -> s.bosses, v -> s.bosses = v);
        slider(t, "wavegen.bosses.from", 0, 240, 5, () -> s.bossFrom, v -> s.bossFrom = v, WaveReport::time);
        slider(t, "wavegen.bosses.every", 5, 90, 5, () -> s.bossEvery, v -> s.bossEvery = v, WaveGenDialog::minutes);
        slider(t, "wavegen.bosses.tiermin", 1, 5, 1, () -> s.bossTierMin, v -> s.bossTierMin = (int)v, v -> "T" + (int)(float)v);
        slider(t, "wavegen.bosses.tiermax", 1, 5, 1, () -> s.bossTierMax, v -> s.bossTierMax = (int)v, v -> "T" + (int)(float)v);
        slider(t, "wavegen.bosses.weight", 0.1f, 5f, 0.1f, () -> s.bossWeight, v -> s.bossWeight = v, WaveGenDialog::mul);
        slider(t, "wavegen.bosses.shield", 0, 100, 0.5f, () -> s.bossShieldHp, v -> s.bossShieldHp = v, WaveGenDialog::hpMul);
        check(t, "wavegen.bosses.escort", () -> s.bossEscort, v -> s.bossEscort = v);
    }

    void tabSpecials(Table t){
        header(t, "wavegen.specials");
        hint(t, "wavegen.specials.hint");
        slider(t, "wavegen.specials.from", 0, 240, 5, () -> s.specialFrom, v -> s.specialFrom = v, WaveReport::time);
        slider(t, "wavegen.specials.perhour", 0, 20, 0.5f, () -> s.specialPerHour, v -> s.specialPerHour = v, v -> Strings.autoFixed(v, 1));
        check(t, "wavegen.specials.rush", () -> s.rush, v -> s.rush = v);
        check(t, "wavegen.specials.air", () -> s.airRaid, v -> s.airRaid = v);
        check(t, "wavegen.specials.naval", () -> s.navalRaid, v -> s.navalRaid = v);
        slider(t, "wavegen.specials.weight", 0.1f, 5f, 0.1f, () -> s.specialWeight, v -> s.specialWeight = v, WaveGenDialog::mul);
        slider(t, "wavegen.specials.breather", 0, 1, 0.05f, () -> s.breatherChance, v -> s.breatherChance = v, WaveGenDialog::pct);
        slider(t, "wavegen.specials.breatherwaves", 1, 20, 1, () -> s.breatherWaves, v -> s.breatherWaves = (int)v, v -> (int)(float)v + "");
    }

    void tabShields(Table t){
        header(t, "wavegen.shields");
        hint(t, "wavegen.shields.hint");
        slider(t, "wavegen.shields.from", 0, 240, 5, () -> s.shieldFrom, v -> s.shieldFrom = v, WaveReport::time);
        slider(t, "wavegen.shields.start", 0, 50, 0.05f, () -> s.shieldStartHp, v -> s.shieldStartHp = v, WaveGenDialog::hpMul);
        slider(t, "wavegen.shields.end", 0, 50, 0.05f, () -> s.shieldEndHp, v -> s.shieldEndHp = v, WaveGenDialog::hpMul);
        slider(t, "wavegen.shields.max", 0, 100, 0.5f, () -> s.shieldMaxHp, v -> s.shieldMaxHp = v, WaveGenDialog::hpMul);

        header(t, "wavegen.statuses");
        hint(t, "wavegen.statuses.hint");
        for(int i = 0; i < WaveGenerator.statusNames.length; i++){
            int idx = i;
            StatusEffect e = WaveGenerator.status(i);
            t.table(c -> {
                c.left();
                c.image(e.uiIcon).size(24f).padRight(6f);
                c.add(e.localizedName + "  [lightgray]HP ×" + Strings.autoFixed(e.healthMultiplier, 2));
            }).padTop(6f).row();
            slider(t, "wavegen.statuses.chance", 0, 1, 0.01f, () -> s.statusChance[idx], v -> s.statusChance[idx] = v, WaveGenDialog::pct);
            slider(t, "wavegen.statuses.from", 0, 240, 5, () -> s.statusFrom[idx], v -> s.statusFrom[idx] = v, WaveReport::time);
        }
    }

    void tabExtra(Table t){
        header(t, "wavegen.payload");
        hint(t, "wavegen.payload.hint");
        check(t, "wavegen.payload.proc", () -> s.payloadDrop, v -> {
            s.payloadDrop = v;
            rebuildSettings();
        });
        if(!s.payloadDrop) t.add("@wavegen.payload.off").color(Color.orange).wrap().width(430f).padBottom(4f).row();
        slider(t, "wavegen.payload.chance", 0, 1, 0.01f, () -> s.payloadChance, v -> s.payloadChance = v, WaveGenDialog::pct);
        slider(t, "wavegen.payload.from", 0, 240, 5, () -> s.payloadFrom, v -> s.payloadFrom = v, WaveReport::time);
        slider(t, "wavegen.payload.tier", 1, 5, 1, () -> s.payloadTier, v -> s.payloadTier = (int)v, v -> "T" + (int)(float)v);

        header(t, "wavegen.directions");
        hint(t, "wavegen.directions.hint");
        if(map.spawns.size < 2) t.add("@wavegen.directions.single").color(Color.orange).row();
        if(s.evenSpawns) t.add("@wavegen.directions.even").color(Color.orange).wrap().width(430f).row();
        check(t, "wavegen.directions.enabled", () -> s.directions, v -> s.directions = v);
        slider(t, "wavegen.directions.share", 0, 1, 0.05f, () -> s.directionShare, v -> s.directionShare = v, WaveGenDialog::pct);
    }

    void tabSpawns(Table t){
        header(t, "wavegen.spawns");
        hint(t, "wavegen.spawns.hint");
        if(map.spawns.isEmpty()){
            t.add("@wavegen.warn.nospawns").color(Color.orange).wrap().width(430f).row();
            return;
        }

        check(t, "wavegen.spawns.even", () -> s.evenSpawns, v -> {
            s.evenSpawns = v;
            rebuildSettings();
        });
        if(!s.evenSpawns) t.table(c -> {
            c.defaults().size(208f, 44f).pad(1f);
            c.button("@wavegen.spawns.rotate", Styles.flatTogglet, () -> {
                s.spawnDuplicate = false;
                changed();
            }).checked(b -> !s.spawnDuplicate);
            c.button("@wavegen.spawns.duplicate", Styles.flatTogglet, () -> {
                s.spawnDuplicate = true;
                changed();
            }).checked(b -> s.spawnDuplicate);
        }).row();
        if(!s.evenSpawns) hint(t, "wavegen.spawns.mode.hint");

        selectedSpawn = Math.min(selectedSpawn, map.spawns.size - 1);
        t.table(c -> {
            c.left().defaults().size(138f, 44f).pad(1f);
            for(int i = 0; i < map.spawns.size; i++){
                int idx = i, pos = map.spawns.get(i);
                boolean custom = s.rule(pos) != null && s.rule(pos).disabled.length > 0;
                c.button((custom ? "[accent]" : "") + Core.bundle.format("wavegen.spawns.item", i + 1, side(pos)), Styles.flatTogglet, () -> {
                    selectedSpawn = idx;
                    rebuildSettings();
                }).checked(b -> selectedSpawn == idx).tooltip(Point2.x(pos) + ", " + Point2.y(pos));
                if(i % 3 == 2) c.row();
            }
        }).padTop(6f).row();

        int pos = map.spawns.get(selectedSpawn);
        t.add(Core.bundle.format("wavegen.spawns.selected", selectedSpawn + 1, Point2.x(pos), Point2.y(pos), side(pos)) +
            (map.waterSpawns.contains(pos) ? ", " + Core.bundle.get("wavegen.spawns.water") : "")).color(Pal.accent).padTop(6f).row();
        //всё разрешено — кнопка запрещает всё, иначе разрешает всё
        boolean allAllowed = s.rule(pos) == null || s.rule(pos).disabled.length == 0;
        t.button(allAllowed ? "@wavegen.spawns.denyall" : "@wavegen.spawns.reset", allAllowed ? Icon.cancel : Icon.refresh, Styles.cleart, () -> {
            if(allAllowed){
                for(WaveGenerator.Tree tree : WaveGenerator.trees()){
                    for(UnitType u : tree.units) s.setSpawnDisabled(pos, u.name, true);
                }
            }else{
                s.clearSpawn(pos);
            }
            rebuildSettings();
            changed();
        }).height(40f).row();

        WaveGenerator.Tree[] trees = WaveGenerator.trees();
        for(WaveGenerator.Tree tree : trees){
            if(tree.erekir && !s.erekir) continue;
            t.table(Tex.pane, c -> {
                c.left();
                c.button(Core.bundle.get("wavegen.tree." + tree.id), Styles.flatTogglet, () -> {
                    boolean allOn = Structs.contains(tree.units, u -> !s.spawnDisabled(pos, u.name));
                    for(UnitType u : tree.units) s.setSpawnDisabled(pos, u.name, allOn);
                    rebuildSettings();
                    changed();
                }).checked(b -> Structs.contains(tree.units, u -> !s.spawnDisabled(pos, u.name))).width(170f).height(44f).with(b -> b.getLabel().setWrap(true));
                for(UnitType u : tree.units){
                    ImageButton b = c.button(new TextureRegionDrawable(u.uiIcon), Styles.clearTogglei, 32f, () -> {
                        s.setSpawnDisabled(pos, u.name, !s.spawnDisabled(pos, u.name));
                        changed();
                    }).size(44f).checked(bt -> !s.spawnDisabled(pos, u.name)).tooltip(u.localizedName + (s.unitDisabled(u.name) ? " (" + Core.bundle.get("wavegen.spawns.offglobal") + ")" : "")).get();
                    b.update(() -> b.getImage().setColor(s.spawnDisabled(pos, u.name) ? Color.darkGray : s.unitDisabled(u.name) ? Color.gray : Color.white));
                }
            }).growX().padTop(2f).row();
        }
    }

    /** Сторона карты, где стоит точка. */
    String side(int pos){
        float dx = Point2.x(pos) - map.width / 2f, dy = Point2.y(pos) - map.height / 2f;
        if(Math.abs(dx) < map.width * 0.15f && Math.abs(dy) < map.height * 0.15f) return Core.bundle.get("wavegen.side.center");
        int i = Mathf.mod(Math.round(Mathf.atan2(dx, dy) * Mathf.radDeg / 45f), 8);
        return Core.bundle.get("wavegen.side." + i);
    }

    void tabLimits(Table t){
        header(t, "wavegen.random");
        slider(t, "wavegen.random.noise", 0, 0.8f, 0.01f, () -> s.noise, v -> s.noise = v, v -> "±" + pct(v));
        slider(t, "wavegen.random.saw", 0, 0.8f, 0.05f, () -> s.saw, v -> s.saw = v, WaveGenDialog::pct);
        slider(t, "wavegen.random.jump", 0.1f, 5f, 0.1f, () -> s.maxJump, v -> s.maxJump = v, v -> "+" + pct(v));

        header(t, "wavegen.limits");
        hint(t, "wavegen.limits.hint");
        slider(t, "wavegen.limits.groups", 10, 150, 1, () -> s.maxGroups, v -> s.maxGroups = (int)v, v -> (int)(float)v + "");
        slider(t, "wavegen.limits.units", 5, 500, 5, () -> s.maxUnitsWave, v -> s.maxUnitsWave = (int)v, v -> (int)(float)v + "");
        slider(t, "wavegen.limits.alive", 20, 2000, 10, () -> s.maxAlive, v -> s.maxAlive = (int)v, v -> (int)(float)v + "");
        slider(t, "wavegen.limits.lifetime", 10, 300, 5, () -> s.unitLifetime, v -> s.unitLifetime = v, v -> (int)(float)v + Core.bundle.get("wavegen.sec"));
        slider(t, "wavegen.limits.deviation", 0.05f, 1f, 0.05f, () -> s.deviationWarn, v -> s.deviationWarn = v, v -> "±" + pct(v));
    }

    // ---------------- виджеты

    void header(Table t, String key){
        t.add("@" + key).color(Pal.accent).padTop(10f).padBottom(2f).row();
        t.image().color(Pal.accent).height(3f).growX().padBottom(4f).row();
    }

    void hint(Table t, String key){
        t.add("@" + key).color(Color.lightGray).wrap().width(430f).padBottom(4f).row();
    }

    void check(Table t, String key, Boolp get, Boolc set){
        t.check("@" + key, get.get(), v -> {
            set.get(v);
            changed();
        }).left().padTop(3f).row();
        if(Core.bundle.has(key + ".hint")) hint(t, key + ".hint");
    }

    void slider(Table t, String key, float min, float max, float step, Floatp get, Floatc set, Func<Float, String> fmt){
        sliderRow(t, key, min, max, step, get, set, fmt);
    }

    /** key — ключ бандла или уже готовый текст. */
    void sliderRow(Table t, String key, float min, float max, float step, Floatp get, Floatc set, Func<Float, String> fmt){
        String name = Core.bundle.has(key) ? Core.bundle.get(key) : key;
        t.table(c -> {
            c.left();
            Label label = new Label("");
            Runnable text = () -> label.setText(name + ": [accent]" + fmt.get(get.get()));
            text.run();
            Slider slider = new Slider(min, max, step, false);
            slider.setValue(get.get());
            slider.moved(v -> {
                set.get(v);
                text.run();
                changed();
            });
            c.add(label).left().growX().row();
            c.add(slider).growX();
        }).growX().padTop(3f).row();
        if(Core.bundle.has(key + ".hint")) hint(t, key + ".hint");
    }

    // ---------------- форматирование

    public static String num(float v){
        if(v >= 1e6f) return Strings.autoFixed(v / 1e6f, 2) + "M";
        if(v >= 1e3f) return Strings.autoFixed(v / 1e3f, 1) + "k";
        return Strings.autoFixed(v, 0);
    }

    /** Число с суффиксом k/M: «15k», «1.5M», «2e6». */
    static float parseNum(String text){
        String v = text.trim().toLowerCase().replace(',', '.');
        float mul = 1f;
        if(v.endsWith("k") || v.endsWith("к")){
            mul = 1e3f;
            v = v.substring(0, v.length() - 1);
        }else if(v.endsWith("m") || v.endsWith("м")){
            mul = 1e6f;
            v = v.substring(0, v.length() - 1);
        }
        try{
            return Float.parseFloat(v) * mul;
        }catch(NumberFormatException e){
            return -1f;
        }
    }

    static String pct(float v){
        return Math.round(v * 100) + "%";
    }

    static String hpMul(float v){
        return "×" + Strings.autoFixed(v, 2) + " HP";
    }

    static String mul(float v){
        return "×" + Strings.autoFixed(v, 2);
    }

    static String minutes(float v){
        return (int)v + " " + Core.bundle.get("wavegen.min");
    }

    static float[] remove(float[] arr, int idx){
        float[] out = new float[arr.length - 1];
        for(int i = 0, j = 0; i < arr.length; i++) if(i != idx) out[j++] = arr[i];
        return out;
    }

    static float[] append(float[] arr, float v){
        float[] out = new float[arr.length + 1];
        System.arraycopy(arr, 0, out, 0, arr.length);
        out[arr.length] = v;
        return out;
    }
}
