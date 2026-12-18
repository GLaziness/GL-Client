package mindustry.client.ui;

import arc.*;
import arc.func.*;
import arc.graphics.*;
import arc.graphics.g2d.*;

import arc.input.KeyCode;
import arc.math.Mathf;

import arc.math.geom.Vec2;
import arc.math.geom.Rect;
import arc.scene.*;
import arc.scene.style.*;
import arc.scene.event.InputEvent;
import arc.scene.event.InputListener;
import arc.scene.event.ElementGestureListener;
import arc.scene.ui.*;
import arc.scene.ui.layout.*;
import arc.struct.*;
import arc.util.*;
import mindustry.*;
import mindustry.ai.ItemUnitStance;
import mindustry.ai.UnitCommand;
import mindustry.ai.UnitStance;
import mindustry.ai.types.BuilderAI;
import mindustry.client.ClientVars;
import mindustry.client.fallen.*;
import mindustry.client.fallen.assistai.*;
import mindustry.client.fallen.miners.MinersFDAI;
import mindustry.client.fallen.miners.MinersSettingsDialog;
import mindustry.client.navigation.BuildPath;
import mindustry.client.navigation.MinePath;
import mindustry.client.navigation.Navigation;
import mindustry.client.navigation.RepairPath;
import mindustry.client.utils.AutoTransfer;
import mindustry.client.utils.BuilderAssist;
import mindustry.client.morj.TransportScan;
import mindustry.ui.dialogs.BaseDialog;
import mindustry.world.blocks.defense.OverdriveProjector;
import mindustry.content.*;
import mindustry.ctype.*;
import mindustry.core.NetClient;
import mindustry.entities.Units;
import mindustry.game.EventType.*;
import mindustry.game.*;
import mindustry.gen.*;
import mindustry.graphics.*;
import mindustry.input.DesktopInput;
import mindustry.type.*;
import mindustry.ui.*;
import mindustry.ui.fragments.ChatFragment;
import mindustry.ui.fragments.HudFragment;
import mindustry.world.*;
import mindustry.world.blocks.ConstructBlock.*;
import mindustry.world.blocks.sandbox.ItemSource;
import mindustry.world.blocks.sandbox.LiquidSource;
import mindustry.world.blocks.sandbox.PowerSource;
import mindustry.world.blocks.sandbox.PowerVoid;
import mindustry.world.blocks.storage.CoreBlock;
import mindustry.world.blocks.units.Reconstructor;
import mindustry.world.blocks.units.UnitFactory;
import arc.struct.Seq;


import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static arc.Core.*;
import static mindustry.Vars.*;
import static mindustry.client.fallen.miners.MinersFDAI.minePolys;

public class PanelFragment extends Table{
    public Table fdpanel; //Создание интерфейса дял кнопок
    public static Seq<Item> itemtomine = new Seq<>(); //Создание выборки для копания
    public static boolean minecopper = true, minelead = true, minetitan = true, minesand = false, minecoal = false, minescrap = false;
    public static boolean mineBerylliumwall, mineGraphiticwall;
    private float brokenFade = 0f;
    public static int max_length = 146;
    private final IntMap<EffState> effStorage = new IntMap<>();
    private float lastEffPrune = 0f;
    private static final Rect viewRect = new Rect();


    private boolean eneblemining = false;
    private boolean viewunitshealth = false;
    private boolean viewunitseffects = false;
    private boolean viewprogressunit = false;
    private boolean viewprogresbuild  = false;
    private boolean viewEfficiency = false;


    public static int currentfollowmode = 0; // 1 - mine, 2 - build, 3 - heal
    public static int prevfollowmode = 0;
    public static boolean forcesavelogs = false;
    public static boolean rtvWaveKey = false;
    public static boolean rtvKey = false;

    private static final GlyphLayout layout = new GlyphLayout();
    private static final StringBuilder sb = new StringBuilder();
    private static final Color tmpCol = new Color();
    private static final Bits tempBits = new Bits();

    //шизааааааааааааааа
    public static boolean triEnabled = false;
    public static int triUnitCount = 11;
    public static float triSize = 90f;
    public static float triRotSpeed = 0.1f;
    public static int triUnitTypeIndex = 0; // Для слайдера типов

    // Отсортированный список типов юнитов
    public static Seq<UnitType> sortedUnitTypes = new Seq<>();
    public static final Seq<Unit> followers = new Seq<>();
    private static int syncTimer = 0;

    public static boolean polyAiMode = Core.settings.getBool("polyAiMode", false);
    public static final SelfBuilderAI aiNotPolyAi = new SelfBuilderAI();



    public PanelFragment(){ //Основной класс


        Events.run(Trigger.update, () -> {
            if(!Vars.state.isMenu()) {
//                FDAutoFill.update();
                CustomBuildLogic.update();
                BaseAlert.update();
                // the logistics counters only run while they are shown
                ThroughputTracker.enabled = viewEfficiency && EfficiencyFilter.logisticsNeeded();
            }
        });

        Events.run(Trigger.draw, () -> { //Постоянный вызов прорисовки
            if(ui.hudfrag.shown) {
                drawBuildings();
                drawUnits();
                FDAutoShoot.drawTarget();
                FDAutoShoot.drawUnitAim();
                TransportScan.draw();
                BaseAlert.draw();
                FDAutoShoot.update();
            }
        });

        Events.on(WaveEvent.class, e -> {
            if (net.client() && rtvWaveKey) {
                Timer.schedule(() -> Call.sendChatMessage("/rtv wave"), 10f);
            }
        });

        Events.on(WorldLoadEvent.class, e -> { //Ивент, срабатывающий при загрузке карты
//            FDEnemyWarning.init();
            initTypes();
            Timer.schedule(() -> {
                if(net.client() && player.unit() != null && player.unit().id != -1){
                    //Call.sendChatMessage("/vanish 1");
                }
                if (net.client() && rtvKey) {
                    Call.sendChatMessage("/rtv");
                }
            }, 5f);
            rebuild();
            itemtomine.clear();
            updatemineitems();
            effStorage.clear();
        });
        Events.on(UnitControlEvent.class, e -> { //Проверка ресурсов при смене юнита
            updatemineitems();
        });
        Events.on(UnitChangeEvent.class, e -> { //Проверка ресурсов при смене юнита
            updatemineitems();
        });

        Events.run(Trigger.update, () -> { //currentfollowmode // 1 - mine, 2 - build, 3 - heal //переключения в режиме афк
            if (player == null || player.unit() == null) return;
            updateTriControl();
//            FDEnemyWarning.update();
            if(Core.settings.getBool("afkmode")){
                if(Navigation.currentlyFollowing == null){currentfollowmode = 1; startmining();}
                else if(Navigation.currentlyFollowing instanceof BuildPath){
                    if(player.unit().plans.size == 0 && control.input.isBuilding ){ currentfollowmode = 1; if(prevfollowmode == 1){startmining();}else{Navigation.follow(new RepairPath(), true); } }
                } else if(Navigation.currentlyFollowing instanceof MinePath){
                    if(player.unit().plans.size != 0 && control.input.isBuilding ) {prevfollowmode = 1; currentfollowmode = 1; Navigation.follow(new BuildPath("self")); } else return;
                }else if(Navigation.currentlyFollowing instanceof RepairPath){
                    if(player.unit().plans.size != 0 && control.input.isBuilding ) {prevfollowmode = 3; currentfollowmode = 3; Navigation.follow(new BuildPath("self")); } else return;
                }
            }
        });
    }

    public static void startInit() {
        mindustry.client.fallen.ActivityLogger.init();
        MinersFDAI.init();
        BuilderAssist.init();
        UnitCommandQueue.init();
        PowerFixer.init();
        ThroughputTracker.init();
        AutoMega.init();
        AutoDrillPlacer.init();
        AntiAttemPatcher.load();
        Log.info("Start init");
    }

    void rebuild(){         //category does not change on rebuild anymore, only on new world load
        Group group = fdpanel.parent;
        int index = fdpanel.getZIndex();
        fdpanel.remove();
        build(group);
        fdpanel.setZIndex(index);
    }

    public void build(Group parent){
        // a rebuilt panel starts at the top: attach it again on the first update
        attachedOffset = -1f;
        attachTimer.reset(0, 20f);
        parent.fill(full -> {
            fdpanel = full;
            full.top().left().visible(() -> ui.hudfrag.shown && !settings.getBool("fdpanel-hidden", false));
            Cell<Table> rootCell = full.table(Tex.buttonEdge4, root -> {
                root.margin(6f, 6f, 8f, 8f);
                root.defaults().growX();

                if(mobile){
                    // GL: on a phone the panel folds into a small "GL" button and scrolls when open,
                    // it covered half the screen; the unit's health is in the vanilla hexagon already
                    boolean open = mobileOpen();
                    root.table(head -> {
                        head.button((open ? "[accent]" : "") + "GL " + (open ? Iconc.upOpen : Iconc.downOpen), Styles.cleart, () -> {
                            settings.put("glpanel-mobile-open", !open);
                            Core.app.post(this::rebuild); // folded, the panel is only as wide as the button
                        }).height(34f).minWidth(90f).growX();
                        if(open){
                            // GL: a phone has no hover, so the tooltips are read in this mode instead
                            head.button(helpMode ? "[accent]?" : "?", Styles.cleart, () -> {
                                helpMode = !helpMode;
                                Core.app.post(this::rebuild);
                            }).height(34f).width(44f).padLeft(4f);
                        }
                    }).growX().row();
                    if(open){
                        if(helpMode) root.add("[lightgray]" + bundle.get("fdpanel.help.hint")).wrap().padBottom(2f).growX().row();
                        root.pane(Styles.noBarPane, this::buildSections)
                            .maxHeight(graphics.getHeight() / Scl.scl(1f) * 0.45f).scrollX(false).growX();
                    }
                }else{
                    buildBars(root);
                    buildSections(root);
                }
            }).left();

            full.update(() -> {
                if(!attachTimer.get(20f)) return;
                float offset = Core.scene.getHeight() - panelsBottom() + Scl.scl(settings.getInt("fdpanel-offset", 0));
                if(Math.abs(offset - attachedOffset) > 0.5f){
                    attachedOffset = offset;
                    rootCell.padTop(Math.max(offset, 0f) / Scl.scl(1f));
                    full.invalidate();
                }
            });
        });
    }

    /** GL: while on, a tap on a panel button shows what it does instead of doing it (a phone has no hover). */
    private static boolean helpMode = false;

    private static boolean mobileOpen(){
        return settings.getBool("glpanel-mobile-open", false);
    }

    private void buildSections(Table root){
        root.defaults().growX();
        buildMining(root);
        buildView(root);
        buildCombat(root);
        buildAuto(root);
        buildServer(root);
    }

    private void buildBars(Table root){
        root.table(bars -> {
            bars.defaults().height(18f).growX().pad(1f);
            bars.add(new Bar(
                () -> {
                    Unit u = player == null ? null : player.unit();
                    return u == null ? bundle.get("fdpanel.hp") : bundle.get("fdpanel.hp") + " " + Mathf.round(u.health) + " / " + Mathf.round(u.maxHealth);
                },
                () -> Pal.health,
                () -> player == null || player.unit() == null ? 0f : Mathf.clamp(player.unit().healthf())
            )).row();
            bars.add(new Bar(
                () -> {
                    Unit u = player == null ? null : player.unit();
                    return bundle.get("fdpanel.shield") + " " + (u == null ? 0 : Mathf.round(u.shield));
                },
                () -> Pal.accent,
                () -> player == null || player.unit() == null ? 0f : Mathf.clamp(player.unit().shield / Math.max(player.unit().maxHealth, 1f))
            ));
        }).padBottom(4f).row();
    }

    private final Interval attachTimer = new Interval();
    private float attachedOffset = -1f;

    /**
     * Lowest bottom edge (in scene coordinates) of the panels stacked along the left edge of the HUD, including the
     * vanilla wave info and panels added by mods. The side panel is attached right under them.
     */
    private float panelsBottom(){
        float[] bottom = {Core.scene.getHeight()};
        collectPanels(ui.hudGroup, bottom);
        return bottom[0];
    }

    private void collectPanels(Group group, float[] bottom){
        for(Element e : group.getChildren()){
            if(e == fdpanel || !e.visible || e.getWidth() <= 0f || e.getHeight() <= 0f) continue;
            // GL Admin Mode attaches its panel under this one, attaching to it back would make both jump
            if(e.name != null && e.name.startsWith("gl-admin")) continue;

            if(e instanceof Table table && table.getBackground() != null){
                Vec2 pos = e.localToStageCoordinates(Tmp.v1.set(0f, 0f));
                float top = pos.y + e.getHeight();
                boolean leftEdge = pos.x <= Scl.scl(10f);
                // only skips tables that cover the screen both ways (dialogs, overlays); in a narrow window or with a
                // big UI scale the wave info alone can be most of the width, and the side panel then went up over it
                boolean small = e.getWidth() < Core.scene.getWidth() * 0.8f || e.getHeight() < Core.scene.getHeight() * 0.8f;
                if(leftEdge && small && top >= Core.scene.getHeight() / 2f){
                    bottom[0] = Math.min(bottom[0], pos.y);
                }
            }

            if(e instanceof Group g) collectPanels(g, bottom);
        }
    }

    /** Icons per row, same idea as the active modes display in the wave panel. */
    private static final int columns = 8;
    /** Tint for switched-off icons, matches the active modes display. */
    private static final Color offColor = new Color(0.4f, 0.4f, 0.4f, 0.55f);

    private static float cellSize(){
        return settings.getInt("buttonsizefdpamel", 30) + 4f;
    }

    private static float iconSize(){
        return Math.max(settings.getInt("buttonsizefdpamel", 30) * 0.8f, 12f);
    }

    private static Drawable icon(UnlockableContent content){
        return new TextureRegionDrawable(content.uiIcon);
    }

    private void buildMining(Table root){
        header(root, "fdpanel.tab.mining");
        iconGrid(root,
            itemToggle(Items.copper, "", () -> minecopper, () -> minecopper = !minecopper),
            itemToggle(Items.lead, "", () -> minelead, () -> minelead = !minelead),
            itemToggle(Items.titanium, "", () -> minetitan, () -> minetitan = !minetitan),
            itemToggle(Items.sand, "", () -> minesand, () -> minesand = !minesand),
            itemToggle(Items.coal, "", () -> minecoal, () -> minecoal = !minecoal),
            itemToggle(Items.scrap, "", () -> minescrap, () -> minescrap = !minescrap),
            itemToggle(Items.beryllium, bundle.get("fdpanel.wall"), () -> mineBerylliumwall, () -> mineBerylliumwall = !mineBerylliumwall),
            itemToggle(Items.graphite, bundle.get("fdpanel.wall"), () -> mineGraphiticwall, () -> mineGraphiticwall = !mineGraphiticwall),

            action(Icon.production, "fdpanel.mine", () -> {
                eneblemining = true;
                startmining();
            }),
            toggle(icon(UnitTypes.mono), "fdpanel.automine", () -> MinersFDAI.autoMiningActive, () -> MinersFDAI.autoMiningActive = !MinersFDAI.autoMiningActive),
            toggle(icon(UnitTypes.poly), "fdpanel.minepolys", () -> minePolys, () -> minePolys = !minePolys),
            toggle(Icon.hammer, "fdpanel.assistbuild", () -> MinersFDAI.autoAssistBuild, () -> MinersFDAI.autoAssistBuild = !MinersFDAI.autoAssistBuild),
            toggle(Icon.commandRally, "fdpanel.respectcommands", () -> MinersFDAI.respectManualCommands, () -> MinersFDAI.respectManualCommands = !MinersFDAI.respectManualCommands),
            toggle(Icon.pause, "fdpanel.afk", () -> settings.getBool("afkmode"), () -> {
                if(!settings.getBool("afkmode")){
                    eneblemining = true;
                    startmining();
                }else{
                    Navigation.stopFollowing();
                }
                settings.put("afkmode", !settings.getBool("afkmode"));
                new Toast(1).add(bundle.get("setting.afkmode.name") + ": " + bundle.get(settings.getBool("afkmode") ? "mod.enabled" : "mod.disabled"));
            }),
            action(Icon.settings, "fdpanel.minerssettings", () -> MinersSettingsDialog.get().show())
        );
    }

    private void buildView(Table root){
        header(root, "fdpanel.tab.view");
        iconGrid(root,
            toggle(icon(Blocks.illuminator), "fdpanel.light", () -> enableLight, () -> enableLight = !enableLight),
            toggle(Icon.add, "fdpanel.unitshealth", () -> viewunitshealth, () -> viewunitshealth = !viewunitshealth),
            toggle(Icon.effect, "fdpanel.unitseffects", () -> viewunitseffects, () -> viewunitseffects = !viewunitseffects),
            toggle(icon(Blocks.groundFactory), "fdpanel.unitsprogress", () -> viewprogressunit, () -> viewprogressunit = !viewprogressunit),
            toggle(Icon.crafting, "fdpanel.buildprogress", () -> viewprogresbuild, () -> viewprogresbuild = !viewprogresbuild),
            withSettings(toggle(Icon.chartBar, "fdpanel.efficiency", () -> viewEfficiency, () -> {
                viewEfficiency = !viewEfficiency;
                if(!viewEfficiency) effStorage.clear();
            }), EfficiencyFilter::show),
            settingToggle(Icon.chartAlt, "fdpanel.prodanal", "prod-anal"),
            settingToggle(Icon.zoom, "fdpanel.transportscan", "transportscan"),
            withSettings(settingToggle(Icon.warning, "fdpanel.basealert", "basealert"), BaseAlert::showSettings),
            withSettings(toggle(Icon.image, "fdpanel.cameraview", CameraViewFrag::shown, CameraViewFrag::toggle), CameraViewFrag::showSettings),
            settingToggle(Icon.eyeOff, "fdpanel.smarttransparency", "smarttransparency"),
            // GL: a phone has no "reset camera" key, so a locked camera could not be released at all
            action(Icon.cancel, "fdpanel.unfollow", HudFragment::stopFollowing)
        );

        header(root, "fdpanel.scan");
        iconGrid(root,
            action(Icon.units, "fdpanel.scan.units", this::checkunits),
            action(icon(Blocks.coreShard), "fdpanel.scan.cores", this::checkcores),
            action(Icon.modeAttack, "fdpanel.scan.spawns", this::checkspawns),
            action(icon(Blocks.itemVoid), "fdpanel.scan.voids", this::checkvoids),
            action(icon(Blocks.itemSource), "fdpanel.scan.sources", this::checksources),
            action(icon(Blocks.worldProcessor), "fdpanel.scan.worldproc", this::checkworldprocc),
            action(icon(UnitTypes.flare), "fdpanel.scan.wave", this::checkNextWave),
            settingToggle(Icon.chat, "fdpanel.unitatchat", "unitatchat")
        );
    }

    private void buildCombat(Table root){
        header(root, "fdpanel.tab.combat");
        iconGrid(root,
            settingToggle(Icon.commandAttack, "fdpanel.smarttargeting", "smarttargeting"),
            settingToggle(icon(Blocks.mender), "fdpanel.smartbuildings", "smartshoot-buildings"),
            settingToggle(new SlashTextureRegionDrawable(Icon.units.getRegion(), Color.white), "fdpanel.ignoreunit", "ignoreunit"),
            settingToggle(new SlashTextureRegionDrawable(Blocks.mender.uiIcon, Color.white), "fdpanel.ignoreheal", "ignoreheal"),
            toggle(Icon.zoom, "fdpanel.aim", () -> FDAutoShoot.viewUnitAim, () -> FDAutoShoot.viewUnitAim = !FDAutoShoot.viewUnitAim),
            autoAction(icon(UnitTypes.mega), "fdpanel.mega", () ->
                ClientVars.clientCommandHandler.handleMessage("!uc " + UnitTypes.mega.localizedName, player), () -> AutoMega.enabled, AutoMega::toggle),
            withSettings(action(icon(Blocks.ripple), "fdpanel.ripplesiege", RippleSiegePlacer::start), RippleSiegePlacer::showSettings)
        );
    }

    private void buildAuto(Table root){
        header(root, "fdpanel.tab.auto");
        iconGrid(root,
            withSettings(toggle(Icon.upload, "fdpanel.autotransfer", () -> settings.getBool("autotransfer"), PanelFragment::toggleAutoTransfer), PanelFragment::showAutoTransferSettings),
            transferTarget(Blocks.duo, "fdpanel.target.turrets", "autotransfer-t-turrets", AutoTransfer.Settings::setTargetTurrets),
            transferTarget(Blocks.siliconSmelter, "fdpanel.target.prod", "autotransfer-t-prod", AutoTransfer.Settings::setTargetProduction),
            transferTarget(Blocks.groundFactory, "fdpanel.target.units", "autotransfer-t-units", AutoTransfer.Settings::setTargetUnitFactories),
            transferTarget(Blocks.additiveReconstructor, "fdpanel.target.recons", "autotransfer-t-recons", AutoTransfer.Settings::setTargetReconstructors),
            transferTarget(Blocks.combustionGenerator, "fdpanel.target.gens", "autotransfer-t-gens", AutoTransfer.Settings::setTargetGenerators),
            // FD's power fixer: only grids short of power get linked to grids with a surplus, nothing is unlinked
            autoAction(Icon.power, "fdpanel.fixpower", PowerFixer::runOnce, () -> PowerFixer.continuous, PowerFixer::toggleContinuous),
            withSettings(toggle(icon(Blocks.mechanicalDrill), "fdpanel.autodrill", AutoDrillPlacer::active, AutoDrillPlacer::toggle), AutoDrillPlacer::showSettings),
            withSettings(toggle(Icon.hammer, "fdpanel.unitautobuild", () -> UnitSchemBuilder.autoMode, UnitSchemBuilder::toggleAutoMode), UnitSchemBuilder::showSettings),
            toggle(Icon.move, "fdpanel.mobilemovement", () -> DesktopInput.mobileMode, () -> {
                DesktopInput.mobileMode = !DesktopInput.mobileMode;
                settings.put("mobilemovement", DesktopInput.mobileMode);
            }),
            withSettings(toggle(icon(UnitTypes.nova), "fdpanel.novaassist", () -> BuilderAssist.enabled, BuilderAssist::toggle), BuilderAssist::showSettings),
            action(Icon.logic, "fdpanel.fixcode", () -> ClientVars.clientCommandHandler.handleMessage("!fixcode r", player)),
            withSettings(settingToggle(Icon.eraser, "fdpanel.schemcleanup", "placeSchematicWithCleanup"), CustomBuildLogic::showProtectedBlocksDialog),
            settingToggle(icon(Blocks.itemBridge), "fdpanel.plastbridges", "plastbridges"),
            withSettings(toggle(icon(UnitTypes.poly), "fdpanel.polyai", () -> polyAiMode, () -> {
                polyAiMode = !polyAiMode;
                settings.put("polyAiMode", polyAiMode);
                if(!polyAiMode){
                    aiNotPolyAi.stopAfk();
                    aiNotPolyAi.clearAiPlans(); // the player's own plans stay
                }
            }), () -> PolySettingsDialog.instance.show())
        );
    }

    private void buildServer(Table root){
        header(root, "fdpanel.tab.server");
        iconGrid(root,
            action(Icon.refresh, "fdpanel.sync", () -> Call.sendChatMessage("/sync")),
            action(Icon.ok, "fdpanel.vote", () -> Call.sendChatMessage("/vote y")),
            autoAction(Icon.map, "fdpanel.rtv", () -> Call.sendChatMessage("/rtv"), () -> rtvKey, () -> rtvKey = !rtvKey),
            autoAction(Icon.waves, "fdpanel.rtvwave", () -> Call.sendChatMessage("/rtv wave"), () -> rtvWaveKey, () -> rtvWaveKey = !rtvWaveKey),
            action(Icon.book, "fdpanel.history", () -> Call.sendChatMessage("/history"))
        );
    }

    /**
     * Toggles auto transfer by the setting, not the flag: MinePath and pvp on io switch the flag off for a while,
     * and flipping the flag then would turn auto transfer on instead of off.
     */
    public static void toggleAutoTransfer(){
        boolean val = !settings.getBool("autotransfer");
        settings.put("autotransfer", val);
        AutoTransfer.enabled = val && !(state.rules.pvp && mindustry.client.utils.Server.io.b());
        new Toast(1).add(bundle.get("client.autotransfer") + ": " + bundle.get(AutoTransfer.enabled ? "mod.enabled" : "mod.disabled"));
    }

    /** FD's addition: the auto transfer settings in one window, made anew each time because the panel buttons change them too. */
    private static void showAutoTransferSettings(){
        BaseDialog dialog = new BaseDialog("@client.fdtrash.autotransfer");
        dialog.addCloseButton();
        dialog.cont.table(t -> {
            t.defaults().left().pad(4);
            t.check("@client.fdtrash.at.enabled", settings.getBool("autotransfer", false), b -> toggleAutoTransfer()).row();
            autotransferCheck(t, "@client.fdtrash.at.fromcores", "autotransfer-fromcores", true, AutoTransfer.Settings::setFromCores);
            autotransferCheck(t, "@client.fdtrash.at.fromcontainers", "autotransfer-fromcontainers", true, AutoTransfer.Settings::setFromContainers);
            autotransferSlider(t, "@client.fdtrash.at.mincore", 5000, settings.getInt("autotransfer-mincoreitems", 10), "", v -> {
                settings.put("autotransfer-mincoreitems", (int)v);
                AutoTransfer.Settings.setMinCoreItems((int)v);
            });
            autotransferSlider(t, "@client.fdtrash.at.delay", 500, settings.getFloat("autotransfer-transferdelay", 60f), " " + bundle.get("gl.ui.ticks"), v -> {
                settings.put("autotransfer-transferdelay", v);
                AutoTransfer.Settings.setDelay(v);
            });
            t.add("@client.fdtrash.autotransfer.filters").padTop(5).row();
            autotransferCheck(t, "@client.fdtrash.at.t_turrets", "autotransfer-t-turrets", false, AutoTransfer.Settings::setTargetTurrets);
            autotransferCheck(t, "@client.fdtrash.at.t_prod", "autotransfer-t-prod", false, AutoTransfer.Settings::setTargetProduction);
            autotransferCheck(t, "@client.fdtrash.at.t_units", "autotransfer-t-units", false, AutoTransfer.Settings::setTargetUnitFactories);
            autotransferCheck(t, "@client.fdtrash.at.t_recons", "autotransfer-t-recons", false, AutoTransfer.Settings::setTargetReconstructors);
            autotransferCheck(t, "@client.fdtrash.at.t_gens", "autotransfer-t-gens", false, AutoTransfer.Settings::setTargetGenerators);
        });
        dialog.show();
    }

    private static void autotransferCheck(Table t, String name, String setting, boolean def, Boolc apply){
        t.check(name, settings.getBool(setting, def), b -> {
            settings.put(setting, b);
            apply.get(b);
        }).row();
    }

    private static void autotransferSlider(Table t, String name, float max, float current, String unit, Floatc apply){
        t.table(s -> {
            s.add(name).minWidth(180).left();
            Slider slider = new Slider(0, max, 1, false);
            slider.setValue(current);
            Label label = new Label((int)current + unit, Styles.outlineLabel);
            slider.changed(() -> {
                apply.get(slider.getValue());
                label.setText((int)slider.getValue() + unit);
            });
            s.add(slider).width(250).padLeft(10);
            s.add(label).width(60).padLeft(10);
        }).row();
    }

    // region panel widgets

    private interface GridEntry{
        void add(Table t);
    }

    /** Group caption: small accent title followed by a line, like the section titles in the game's dialogs. */
    private static void header(Table root, String key){
        root.table(h -> {
            h.left();
            h.add(bundle.get(key)).color(Pal.accent).padRight(6f).get().setFontScale(0.8f);
            h.image().color(Pal.accent).height(2f).growX();
        }).growX().padTop(4f).padBottom(1f).row();
    }

    /** Lays icons out {@link #columns} per row. A {@code null} entry ends the current row early. */
    private static void iconGrid(Table root, GridEntry... entries){
        root.table(g -> {
            g.left().defaults().size(cellSize()).pad(1f);
            int col = 0;
            for(GridEntry entry : entries){
                if(entry == null || col == columns){
                    g.row();
                    col = 0;
                    if(entry == null) continue;
                }
                entry.add(g);
                col++;
            }
        }).left().row();
    }

    /** Name and, when the bundle has one, a longer description underneath. */
    private static String tooltip(String key){
        String tip = key + ".tooltip";
        return bundle.get(key) + (bundle.has(tip) ? "\n[lightgray]" + bundle.get(tip) : "");
    }

    /** Like {@link Styles#clearNonei}, but without image colors (the entries tint the icon) and with an accent tint while switched on. */
    private static ImageButton.ImageButtonStyle iconStyle;

    /** @param state for switches: shown in the tooltip as on/off; {@code null} for one-off actions */
    private static Cell<ImageButton> iconButton(Table g, Drawable icon, String tooltipText, @Nullable Boolp state, Runnable action){
        if(iconStyle == null){
            iconStyle = new ImageButton.ImageButtonStyle(){{
                up = Styles.none;
                over = Styles.flatOver;
                down = Styles.flatDown;
                checked = ((TextureRegionDrawable)Tex.whiteui).tint(Pal.accent.r, Pal.accent.g, Pal.accent.b, 0.3f);
            }};
        }
        return g.button(icon, iconStyle, iconSize(), () -> {
            if(helpMode){
                ui.showInfo(tooltipText + (state == null ? "" : "\n\n" + (state.get()
                    ? "[accent]" + bundle.get("fdpanel.on") : "[lightgray]" + bundle.get("fdpanel.off"))));
                return;
            }
            action.run();
        }).tooltip(t -> {
            t.background(Styles.black6).margin(4f);
            // long descriptions wrap instead of stretching across the whole screen
            Label label = new Label(tooltipText, Styles.outlineLabel);
            float width = Math.min(label.getPrefWidth() / Scl.scl(1f), 340f);
            label.setWrap(true);
            t.add(label).width(width).left();
            if(state != null){
                t.row();
                t.label(() -> state.get() ? "[accent]" + bundle.get("fdpanel.on") : "[lightgray]" + bundle.get("fdpanel.off")).style(Styles.outlineLabel).left();
            }
        });
    }

    /** Keys of the switches whose saved state was already applied this launch. */
    private static final ObjectSet<String> restored = new ObjectSet<>();

    /**
     * Makes a panel switch keep its state between launches: the saved state is applied once per launch,
     * and any change (from the panel, a hotkey or a dialog) is written back to the settings.
     */
    private static void remember(String key, Boolp on, Runnable flip){
        if(!restored.add(key)) return;
        String setting = "glpanel-" + key;
        if(settings.has(setting) && settings.getBool(setting) != on.get()) flip.run();
    }

    private static void save(String key, boolean value){
        String setting = "glpanel-" + key;
        if(settings.getBool(setting, !value) != value) settings.put(setting, value);
    }

    /** Switch: highlighted and bright while on, dimmed like the active modes display while off. Remembers its state. */
    private static GridEntry toggle(Drawable icon, String key, Boolp on, Runnable flip){
        return savedToggle(icon, key, on, flip, tooltip(key));
    }

    private static GridEntry savedToggle(Drawable icon, String key, Boolp on, Runnable flip, String tooltipText){
        remember(key, on, flip);
        return g -> iconButton(g, icon, tooltipText, on, flip).update(b -> {
            save(key, on.get());
            b.setChecked(on.get());
            b.getImage().setColor(on.get() ? Color.white : offColor);
        });
    }

    private static GridEntry toggle(Drawable icon, Boolp on, Runnable flip, String tooltipText){
        return g -> iconButton(g, icon, tooltipText, on, flip).update(b -> {
            b.setChecked(on.get());
            b.getImage().setColor(on.get() ? Color.white : offColor);
        });
    }

    private static GridEntry settingToggle(Drawable icon, String key, String setting){
        return toggle(icon, () -> settings.getBool(setting, false), () -> settings.put(setting, !settings.getBool(setting, false)), tooltip(key));
    }

    /** One-off action, always drawn bright. */
    private static GridEntry action(Drawable icon, String key, Runnable action){
        return g -> iconButton(g, icon, tooltip(key), null, action).update(b -> b.setChecked(false));
    }

    /** Adds a right click action (opening the settings of the feature) to a grid entry. */
    private static GridEntry withSettings(GridEntry entry, Runnable openSettings){
        return g -> {
            entry.add(g);
            secondary(g.getChildren().peek(), openSettings);
        };
    }

    /** The second action of a button: right click, or a long press on a phone (which then does not also click). */
    private static void secondary(Element button, Runnable action){
        button.addListener(new InputListener(){
            @Override
            public boolean touchDown(InputEvent e, float x, float y, int pointer, KeyCode key){
                if(key == KeyCode.mouseRight){
                    action.run();
                    return true;
                }
                return false;
            }
        });
        if(!mobile) return;
        button.addListener(new ElementGestureListener(20f, 0.4f, 0.5f, 0.15f){ // half a second, not 1.1 s
            @Override
            public boolean longPress(Element element, float x, float y){
                if(button instanceof Button b) b.getClickListener().cancel();
                if(!helpMode) action.run(); // in help mode the tap already explains the button
                return true;
            }
        });
    }

    /** Left click runs the action once, right click toggles running it automatically (highlighted while automatic). */
    private static GridEntry autoAction(Drawable icon, String key, Runnable action, Boolp auto, Runnable toggleAuto){
        remember(key, auto, toggleAuto);
        return g -> {
            ImageButton b = iconButton(g, icon, tooltip(key) + "\n[lightgray]" + bundle.get("fdpanel.autohint"), auto, action).get();
            b.update(() -> {
                save(key, auto.get());
                b.setChecked(auto.get());
                b.getImage().setColor(auto.get() ? Pal.accent : Color.white);
            });
            secondary(b, toggleAuto);
        };
    }

    /** Mining ore selector. */
    private GridEntry itemToggle(Item item, String suffix, Boolp on, Runnable flip){
        return savedToggle(icon(item), "mine." + item.name, on, () -> {
            flip.run();
            updatemineitems();
        }, bundle.get("fdpanel.mineitem") + ": " + item.localizedName + (suffix.isEmpty() ? "" : " (" + suffix + ")"));
    }

    private static GridEntry transferTarget(Block block, String key, String setting, Boolc apply){
        return toggle(icon(block), () -> settings.getBool(setting, false), () -> {
            boolean val = !settings.getBool(setting, false);
            settings.put(setting, val);
            apply.get(val);
        }, bundle.get("fdpanel.transfer") + ": " + bundle.get(key));
    }

    // endregion

    public void updateTriControl() {
        if (!triEnabled || !Vars.state.isGame() || Vars.player.unit() == null) return;
        if(triUnitTypeIndex < 0 || triUnitTypeIndex >= sortedUnitTypes.size) return;

        UnitType currentType = sortedUnitTypes.get(triUnitTypeIndex);

        // 1. Очистка и поиск юнитов
        followers.removeAll(u -> !u.isValid() || u.team != Vars.player.team() || u.type != currentType);

        if (followers.size < triUnitCount) {
            Groups.unit.each(u -> {
                if (followers.size < triUnitCount && u.type == currentType && u.team == Vars.player.team() && !followers.contains(u)) {
                    followers.add(u);
                }
            });
        }
        if (followers.size > triUnitCount) followers.truncate(triUnitCount);

        // 2. Команды (раз в 5 тиков для оптимизации сетевого трафика)
        syncTimer++;
        if (syncTimer % 30 != 0) return;

        float baseRotation = Time.time * triRotSpeed;

        for (int i = 0; i < followers.size; i++) {
            Unit unit = followers.get(i);

            // --- ЛОГИКА АТАКИ ---
            // Ищем ближайшего врага в радиусе обзора юнита (или фиксированном, напр. 250 пикселей)
            float range = unit.range();
            Unit target = Units.closestEnemy(unit.team, unit.x, unit.y, range, u ->
                    // Передаем два аргумента: targetAir и targetGround
                    u.checkTarget(unit.type.targetAir, unit.type.targetGround)
            );

            if (target != null) {
                // Атака цели
                Call.commandUnits(Vars.player, new int[]{unit.id}, null, target, new Vec2(target.x, target.y), false, true);
                continue;
            }

            // --- ЛОГИКА ТРЕУГОЛЬНИКА (если врагов нет) ---
            float progress = (float) i / Math.max(1, followers.size);
            float sideProgress = (progress * 3f) % 1f;
            int side = Mathf.floor(progress * 3f);

            float a1 = baseRotation + (side * 120f);
            float a2 = baseRotation + ((side + 1) * 120f);

            float x1 = Vars.player.x + Mathf.cosDeg(a1) * triSize;
            float y1 = Vars.player.y + Mathf.sinDeg(a1) * triSize;
            float x2 = Vars.player.x + Mathf.cosDeg(a2) * triSize;
            float y2 = Vars.player.y + Mathf.sinDeg(a2) * triSize;

            float tx = Mathf.lerp(x1, x2, sideProgress);
            float ty = Mathf.lerp(y1, y2, sideProgress);

            Call.commandUnits(Vars.player, new int[]{unit.id}, null, null, new Vec2(tx, ty), false, true);
        }
    }


    //Копание всех всем
    private void autoAssignMiningUnits() {
        if (player.unit() == null) return;

        // Списки ID юнитов по типам
        IntSeq t1Ids = new IntSeq();
        IntSeq t2Ids = new IntSeq();
        IntSeq t3Ids = new IntSeq();

        // 1. Собираем всех юнитов в группы по типам
        for (Unit u : Groups.unit) {
            if (u.team != player.team() || !u.isCommandable()) continue;

            if (u.type == UnitTypes.mono) t1Ids.add(u.id);
            else if (u.type == UnitTypes.poly || u.type == UnitTypes.pulsar) t2Ids.add(u.id);
            else if (u.type == UnitTypes.mega || u.type == UnitTypes.quasar) t3Ids.add(u.id);
        }

        // 2. Определяем наборы ресурсов для активации
        Item[] t1Targets = {Items.copper, Items.lead, Items.sand};
        Item[] t2Targets = {Items.copper, Items.lead, Items.sand, Items.coal};
        Item[] t3Targets = {Items.copper, Items.lead, Items.sand, Items.coal, Items.titanium};

        // 3. Отдаем приказы
        assignGroup(t1Ids, t1Targets);
        assignGroup(t2Ids, t2Targets);
        assignGroup(t3Ids, t3Targets);
    }

    private void assignGroup(IntSeq ids, Item[] items) {
        if (ids.isEmpty()) return;
        int[] rawIds = ids.toArray();

        // А. Переводим в режим добычи
        Call.setUnitCommand(player, rawIds, UnitCommand.mineCommand);

        // Б. Выключаем режим "Авто" , так как она мешает выбору конкретных ресурсов
        Call.setUnitStance(player, rawIds, UnitStance.mineAuto, false);

        // В. Включаем КАЖДЫЙ нужный ресурс по очереди
        for (Item item : items) {
            UnitStance stance = ItemUnitStance.getByItem(item);
            if (stance != null) {
                Call.setUnitStance(player, rawIds, stance, true);
            }
        }
    }

    private void checkspawns() {
        if(!state.hasSpawns()) return;

        StringBuilder sb = new StringBuilder();
        sb.append(": ");
        int num = 0;

        for(Tile tile: spawner.getSpawns()){
            sb.append("(").append(Mathf.ceil(tile.x)).append(",").append(Mathf.ceil(tile.y)).append(");");
            num++;
        }

        if(sb.length() > 2){
            String uspawns = "Spawns(" + num + ")" + sb.toString();

            if ((max_length != 0) && (uspawns.length() >= max_length)) {
                uspawns = uspawns.substring(0, max_length);
            }

            if(settings.getBool("unitatchat")){
                Call.sendChatMessage(uspawns);
            } else {
                ChatFragment.ChatMessage msg = ui.chatfrag.addMessage(uspawns, null, null, "", uspawns);
                NetClient.findCoords(msg);
            }
        }
    }

    public static void startmining() {
        if(player.team().data().core() == null) return;
        currentfollowmode = 1;
        Navigation.follow( new MinePath(itemtomine, player.team().data().core().storageCapacity), true);
    }

    private void checkvoids() {
        Threads.daemon(() -> {
            StringBuilder sb = new StringBuilder();
            sb.append(":");

            for(Tile tile : world.tiles) {
                if (tile.block() instanceof PowerVoid) { sb.append("(").append(tile.x).append(",").append(tile.y).append(");"); }
            }

            Core.app.post(() -> {
                if (player == null || player.unit() == null) return;

                if(sb.length() > 1) {
                    String ucont = sb.toString();
                    String prefix = "[#fa]Power Voids:[white] ";
                    String fullMessage = prefix + ucont;

                    if ((max_length != 0) && (fullMessage.length() >= max_length)) {
                        fullMessage = fullMessage.substring(0, max_length);
                    }

                    if(Core.settings.getBool("unitatchat")){
                        if(state.rules.pvp) {
                            Call.sendChatMessage("/t " + fullMessage);
                        } else {
                            Call.sendChatMessage(fullMessage);
                        }
                    } else {
                        if (fullMessage.length() > 1000) fullMessage = fullMessage.substring(0, 1000) + "... [gray](truncated)";
                        ChatFragment.ChatMessage msg = ui.chatfrag.addMessage(fullMessage, null, null, "", fullMessage);
                        NetClient.findCoords(msg);
                    }
                }
            });
        });
    }

    private void checksources() {
        Threads.daemon(() -> {
            if (world.tiles == null) return;
            ObjectMap<Team, StringBuilder> teamBuilders = new ObjectMap<>();
            for (Team t : Team.all) teamBuilders.put(t, new StringBuilder().append(":"));

            for (Tile tile : world.tiles) {
                if (tile.build != null && tile.build.tile == tile) {
                    Block block = tile.build.block;
                    if (block instanceof ItemSource || block instanceof PowerSource || block instanceof LiquidSource) {
                        Team team = tile.build.team;
                        StringBuilder sb = teamBuilders.get(team);
                        if (sb != null) sb.append(Fonts.getUnicodeStr(block.name)).append("(").append(tile.x).append(",").append(tile.y).append(");");
                    }
                }
            }

            Core.app.post(() -> {
                if (player == null || player.unit() == null) return;
                for (ObjectMap.Entry<Team, StringBuilder> entry : teamBuilders.entries()) {
                    Team cteam = entry.key;
                    StringBuilder sb = entry.value;

                    if (sb.length() > 1) {
                        String content = sb.toString();
                        boolean atChat = Core.settings.getBool("unitatchat");
                        String fullMessage = "[#" + cteam.color + "]" + cteam.name + (atChat ? "[white]" : "[]") + content;

                        if (atChat) {
                            if (max_length != 0 && fullMessage.length() >= max_length) fullMessage = fullMessage.substring(0, max_length);
                            if (state.rules.pvp) Call.sendChatMessage("/t " + fullMessage); else Call.sendChatMessage(fullMessage);
                        } else {
                            if (fullMessage.length() > 1000) fullMessage = fullMessage.substring(0, 1000) + "... [gray](truncated)";
                            ChatFragment.ChatMessage msg = ui.chatfrag.addMessage(fullMessage, null, null, "", fullMessage);
                            NetClient.findCoords(msg);
                        }
                    }
                }
            });
        });
    }

    private void checkworldprocc() {
        Threads.daemon(() -> {
            ObjectMap<Team, StringBuilder> teamBuilders = new ObjectMap<>();
            for (Team t : Team.all) teamBuilders.put(t, new StringBuilder().append(":"));

            for(Tile tile : world.tiles) {
                if(tile.build != null && tile.build.tile == tile && tile.build.block == Blocks.worldProcessor) {
                    Team team = tile.build.team;
                    StringBuilder sb = teamBuilders.get(team);
                    if (sb != null) sb.append(Fonts.getUnicodeStr(Blocks.worldProcessor.name)).append("(").append(tile.x).append(", ").append(tile.y).append("); ");
                }
            }

            Core.app.post(() -> {
                if (player == null || player.unit() == null) return;
                for(ObjectMap.Entry<Team, StringBuilder> entry : teamBuilders.entries()) {
                    StringBuilder sb = entry.value;
                    if(sb.length() > 1) {
                        Team cteam = entry.key;
                        boolean atChat = Core.settings.getBool("unitatchat");
                        String fullMessage = "[#" + cteam.color + "]" + cteam.name + (atChat ? "[white]" : "[]") + sb.toString();

                        if (atChat) {
                            if (max_length != 0 && fullMessage.length() >= max_length) fullMessage = fullMessage.substring(0, max_length);
                            if (state.rules.pvp) Call.sendChatMessage("/t " + fullMessage); else Call.sendChatMessage(fullMessage);
                        } else {
                            if (fullMessage.length() > 1000) fullMessage = fullMessage.substring(0, 1000) + "... [gray](truncated)";
                            ChatFragment.ChatMessage msg = ui.chatfrag.addMessage(fullMessage, null, null, "", fullMessage);
                            NetClient.findCoords(msg);
                        }
                    }
                }
            });
        });
    }

    /**
     * Next wave enemy composition (side panel).
     * Same routing as Eye of Sauron: public chat only when "Unit in chat" ({@code unitatchat}) is on.
     */
    private void checkNextWave(){
        if(state.isMenu() || state.rules == null || state.rules.spawns == null) return;

        int displayWave = Math.max(state.wave, 1);
        int internalWave = displayWave - 1;
        int spawnCount = Math.max(spawner.getSpawns() != null ? spawner.getSpawns().size : 0, 1);
        boolean toChat = settings.getBool("unitatchat");

        // Aggregate unit type (+ optional status) → count for this wave
        ObjectMap<String, Integer> counts = new ObjectMap<>();
        ObjectMap<String, UnitType> types = new ObjectMap<>();
        ObjectMap<String, StatusEffect> effects = new ObjectMap<>();
        int totalUnits = 0;
        float totalHp = 0f, totalShield = 0f;

        for(SpawnGroup group : state.rules.spawns){
            if(group == null || group.type == null) continue;
            int amt = group.getSpawned(internalWave);
            if(amt <= 0) continue;

            int finalAmt = amt * (group.spawn == -1 ? spawnCount : 1);
            StatusEffect eff = (group.effect == null || group.effect == StatusEffects.none) ? null : group.effect;
            String key = group.type.name + (eff != null ? ":" + eff.name : "");

            counts.put(key, counts.get(key, 0) + finalAmt);
            types.put(key, group.type);
            if(eff != null) effects.put(key, eff);

            totalUnits += finalAmt;
            totalHp += group.type.health * finalAmt;
            totalShield += group.getShield(internalWave) * finalAmt;
        }

        if(counts.isEmpty()){
            postWaveInfo("Wave " + displayWave + ": —", toChat);
            return;
        }

        // Sort keys by count desc for readable summary
        Seq<String> keys = counts.keys().toSeq();
        keys.sort((a, b) -> Integer.compare(counts.get(b), counts.get(a)));

        StringBuilder body = new StringBuilder();
        for(String key : keys){
            UnitType type = types.get(key);
            StatusEffect eff = effects.get(key);
            int n = counts.get(key);
            body.append(Fonts.getUnicodeStr(type.name)).append("x").append(n);
            if(eff != null){
                body.append(Fonts.getUnicodeStr(eff.name));
            }
            body.append(" ");
        }

        String hpStr = totalHp >= 1000 ? Strings.fixed(totalHp / 1000f, 1) + "k" : String.valueOf(Math.round(totalHp));
        String shStr = totalShield >= 1000 ? Strings.fixed(totalShield / 1000f, 1) + "k" : String.valueOf(Math.round(totalShield));

        String units = body.toString().trim();
        if(toChat){
            // Plain text: the chat color style from the settings is applied on sending
            postWaveInfo("Wave " + displayWave + ": " + units + " | HP " + hpStr
                + (totalShield > 0 ? " | Sh " + shStr : ""), true);
        }else{
            postWaveInfo("[accent]Wave " + displayWave + ":[] " + units + " [gray]|[] [scarlet]HP[] " + hpStr
                + (totalShield > 0 ? " [gray]|[] [sky]Sh[] " + shStr : ""), false);
        }
    }

    private void postWaveInfo(String message, boolean toPublicChat){
        if(message == null || message.isEmpty()) return;
        if(toPublicChat){
            ui.chatfrag.sendStyled(message, state.rules.pvp);
        }else{
            String local = message.length() > 1000 ? message.substring(0, 1000) + "..." : message;
            ui.chatfrag.addMessage(local, null, null, "", local);
        }
    }

    private void checkcores() {
        Threads.daemon(() -> {
            ObjectMap<Team, StringBuilder> teamBuilders = new ObjectMap<>();
            ObjectMap<Team, Integer> teamCounters = new ObjectMap<>();

            for (Team t : Team.all) {
                teamBuilders.put(t, new StringBuilder().append(":"));
                teamCounters.put(t, 0);
            }

            for(Tile tile : world.tiles) {
                if(tile.build instanceof CoreBlock.CoreBuild && tile.build.tile == tile) {
                    Team team = tile.build.team;
                    StringBuilder sb = teamBuilders.get(team);

                    if (sb != null) {
                        sb.append(Fonts.getUnicodeStr(tile.build.block.name))
                                .append("(")
                                .append(tile.x)
                                .append(", ")
                                .append(tile.y)
                                .append("); ");

                        teamCounters.put(team, teamCounters.get(team) + 1);
                    }
                }
            }

            Core.app.post(() -> {
                if (player == null || player.unit() == null) return;

                for(ObjectMap.Entry<Team, StringBuilder> entry : teamBuilders.entries()) {
                    StringBuilder sb = entry.value;
                    if(sb.length() > 1) {
                        Team cteam = entry.key;
                        int count = teamCounters.get(cteam);
                        String content = sb.toString();
                        String fullMessage;

                        if(Core.settings.getBool("unitatchat")){
                            fullMessage = "[#" + cteam.color + "]" + cteam.name + "(" + count + ")[white]" + content;

                            if ((max_length != 0) && (fullMessage.length() >= max_length)) {
                                fullMessage = fullMessage.substring(0, max_length);
                            }

                            if(state.rules.pvp) Call.sendChatMessage("/t " + fullMessage);
                            else Call.sendChatMessage(fullMessage);
                        } else {
                            fullMessage = "[#" + cteam.color + "]" + cteam.name + "(" + count + ")[]" + content;
                            if (fullMessage.length() > 1000) fullMessage = fullMessage.substring(0, 1000) + "... [gray](truncated)";
                            ChatFragment.ChatMessage msg = ui.chatfrag.addMessage(fullMessage, null, null, "", fullMessage);
                            NetClient.findCoords(msg);
                        }
                    }
                }
            });
        });
    }

    private void checkunits() {
        Threads.daemon(() -> {
            ObjectMap<Team, ObjectIntMap<UnitType>> teamUnitMap = new ObjectMap<>();

            for (Unit unit : Groups.unit) {
                if (unit == null || unit.type == null) continue;

                Team team = unit.team;
                if (!teamUnitMap.containsKey(team)) {
                    teamUnitMap.put(team, new ObjectIntMap<>());
                }

                ObjectIntMap<UnitType> counts = teamUnitMap.get(team);
                counts.put(unit.type, counts.get(unit.type, 0) + 1);
            }

            Seq<String> messagesToSend = new Seq<>();
            StringBuilder currentBatch = new StringBuilder();

            for (Team team : Team.all) {
                if (!teamUnitMap.containsKey(team)) continue;

                ObjectIntMap<UnitType> counts = teamUnitMap.get(team);
                if (counts.size == 0) continue;

                StringBuilder teamSb = new StringBuilder();
                String color = Core.settings.getBool("unitatchat") ? "[#" + team.color + "]" : "[#" + team.color + "]";
                String reset = Core.settings.getBool("unitatchat") ? "[white]" : "[]";

                teamSb.append(color).append(team.name).append(reset).append(":");

                for (ObjectIntMap.Entry<UnitType> entry : counts.entries()) {
                    teamSb.append(Fonts.getUnicodeStr(entry.key.name))
                            .append(entry.value)
                            .append(";");
                }

                String teamString = teamSb.toString();

                if (currentBatch.length() + teamString.length() + 3 < max_length) {
                    if (currentBatch.length() > 0) currentBatch.append(" | ");
                    currentBatch.append(teamString);
                } else {
                    if (currentBatch.length() > 0) {
                        messagesToSend.add(currentBatch.toString());
                        currentBatch.setLength(0);
                    }

                    if (teamString.length() >= max_length) {
                        messagesToSend.add(teamString.substring(0, Math.min(teamString.length(), max_length)));
                    } else {
                        currentBatch.append(teamString);
                    }
                }
            }

            if (currentBatch.length() > 0) {
                messagesToSend.add(currentBatch.toString());
            }

            Core.app.post(() -> {
                if (player == null || messagesToSend.isEmpty()) return;

                for (int i = 0; i < messagesToSend.size; i++) {
                    String msg = messagesToSend.get(i);

                    Timer.schedule(() -> {
                        if (player == null) return;

                        if (Core.settings.getBool("unitatchat")) {
                            if (state.rules.pvp) Call.sendChatMessage("/t " + msg);
                            else Call.sendChatMessage(msg);
                        } else {
                            ChatFragment.ChatMessage m = ui.chatfrag.addMessage(msg, null, null, "", msg);
                            NetClient.findCoords(m);
                        }
                    }, i * 1.1f);
                }
            });
        });
    }
    private void oldcheckunits() {
        Threads.daemon(() -> {
            Seq<String> messagesToSend = new Seq<>();
            StringBuilder currentBatch = new StringBuilder();

            for(Team team : Team.all) {
                if (team.data().unitCount == 0) continue;

                StringBuilder teamSb = new StringBuilder();
                boolean hasUnits = false;

                if(Core.settings.getBool("unitatchat")){
                    teamSb.append("[#").append(team.color).append("]").append(team.name).append("[white]:");
                } else {
                    teamSb.append("[#").append(team.color).append("]").append(team.name).append("[]:");
                }

                for(UnitType type : content.units()) {
                    int count = team.data().countType(type);
                    if(count > 0) {
                        teamSb.append(Fonts.getUnicodeStr(type.name)).append(count).append(";");
                        hasUnits = true;
                    }
                }

                if(!hasUnits) continue;

                String teamString = teamSb.toString();

                if (currentBatch.length() + teamString.length() < max_length) {
                    if (currentBatch.length() > 0) currentBatch.append(" | ");
                    currentBatch.append(teamString);
                }
                else {
                    if (currentBatch.length() > 0) {
                        messagesToSend.add(currentBatch.toString());
                        currentBatch.setLength(0);
                    }

                    if (teamString.length() >= max_length && max_length != 0) {
                        messagesToSend.add(teamString.substring(0, max_length));
                    } else {
                        currentBatch.append(teamString);
                    }
                }
            }

            if (currentBatch.length() > 0) {
                messagesToSend.add(currentBatch.toString());
            }

            Core.app.post(() -> {
                if (player == null || player.unit() == null) return;
                if (messagesToSend.isEmpty()) return;

                for (int i = 0; i < messagesToSend.size; i++) {
                    String msg = messagesToSend.get(i);

                    Timer.schedule(() -> {
                        if (player == null) return;

                        if(Core.settings.getBool("unitatchat")){
                            if(state.rules.pvp) {
                                Call.sendChatMessage("/t " + msg);
                            } else {
                                Call.sendChatMessage(msg);
                            }
                        } else {
                            ChatFragment.ChatMessage m = ui.chatfrag.addMessage(msg, null, null, "", msg);
                            NetClient.findCoords(m);
                        }
                    }, i * 1.1f);
                }
            });
        });
    }

    private static class EffState {
        float prevValue = 0;
        float currentValue = 0;
        float startTime = 0;
        float lastUpdate = 0;

        /** Начать окно заново, взяв текущую эффективность как стартовую оценку. */
        void reset(float now, float points){
            prevValue = points;
            currentValue = 0;
            startTime = now;
            lastUpdate = now;
        }
    }

    private float getSmoothEfficiency(Building build) {
        float windowTicks = ThroughputTracker.window() * 60f; // время замера из настроек эффективности
        float now = Time.time;

        // Эффективность умножаем на скорость времени (Overdrive).
        // Сам ускоритель не ускоряет себя, для него важно только, работает ли он.
        float points = build instanceof OverdriveProjector.OverdriveBuild ? build.efficiency : build.efficiency * build.timeScale();

        // Раз в 10 сек выкидываем записи о снесённых/давно не видимых постройках, иначе карта только растёт
        if(now - lastEffPrune > windowTicks){
            lastEffPrune = now;
            var it = effStorage.entries();
            while(it.hasNext()){
                if(now - it.next().value.lastUpdate > windowTicks) it.remove();
            }
        }

        EffState state = effStorage.get(build.id);

        if (state == null) {
            state = new EffState();
            state.reset(now, points);
            effStorage.put(build.id, state);
            return points;
        }

        float passedTime = now - state.lastUpdate;

        // Постройка была за экраном (не опрашивалась) - иначе весь пропуск засчитался бы по текущему
        // значению и дал бы скачок на сотни процентов
        if(passedTime > 30f){
            state.reset(now, points);
            return points;
        }

        float elapsedSinceStart = now - state.startTime;
        if (elapsedSinceStart > windowTicks) {
            state.prevValue = state.currentValue / elapsedSinceStart;
            state.currentValue = 0;
            state.startTime = now;
            elapsedSinceStart = 0;
        }

        state.currentValue += passedTime * points;
        state.lastUpdate = now;

        float measurement = Math.min(1f, elapsedSinceStart / windowTicks);
        return (state.currentValue / windowTicks) + (state.prevValue * (1f - measurement));
    }

    public static void initTypes() {
        sortedUnitTypes = content.units().copy()
                .select(u -> !u.internal && !u.hidden)
                .sort(u -> u.health);
    }

    private static void updatemineitems() { //Выбор руд
        itemtomine.clear();

        // Юниты Эрекира не копают серпуловские руды
        UnitType type = player.unit() == null ? null : player.unit().type;
        boolean erekirUnit = type == UnitTypes.evoke || type == UnitTypes.incite || type == UnitTypes.emanate;

        if(!erekirUnit){
            if(minecopper) itemtomine.add(Items.copper);
            if(minelead) itemtomine.add(Items.lead);
            if(minesand) itemtomine.add(Items.sand);
            if(minecoal) itemtomine.add(Items.coal);
            if(minescrap) itemtomine.add(Items.scrap);
            if(minetitan) itemtomine.add(Items.titanium);
        }
        if(mineBerylliumwall) itemtomine.add(Items.beryllium);
        if(mineGraphiticwall) itemtomine.add(Items.graphite);
    }

    /** Готовит общий шрифт для подписей в мире; вызывающий обязан вызвать {@link #endWorldText}. */
    private static Font beginWorldText(){
        Font font = Fonts.outline;
        font.setUseIntegerPositions(false);
        font.getData().setScale(0.25f / Scl.scl(1.0f));
        font.setColor(Color.white);
        return font;
    }

    /** Возвращает общий UI-шрифт в исходное состояние, иначе цвет/масштаб "протекают" в интерфейс. */
    private static void endWorldText(Font font, boolean ints){
        font.setUseIntegerPositions(ints);
        font.getData().setScale(1f);
        font.setColor(Color.white);
        Draw.reset();
    }

    /** Видимая область камеры с запасом, в мировых координатах. */
    private static Rect viewBounds(){
        return Core.camera.bounds(viewRect).grow(tilesize * 4f);
    }

    private void drawBuildings() {
        if (!viewprogressunit && !viewprogresbuild && !viewEfficiency) return;

        int effMin = settings.getInt("eff-min", 0), effMax = settings.getInt("eff-max", 100), iconPos = settings.getInt("eff-iconpos", 0);
        Rect view = viewBounds();
        boolean ints = Fonts.outline.usesIntegerPositions();
        Font font = beginWorldText();

        for(Building bui : Groups.build) {
            if(!view.contains(bui.x, bui.y)) continue;

            if (viewprogressunit) {             // --- ЛОГИКА ФАБРИК ---
                float prog = 0;
                if (bui instanceof UnitFactory.UnitFactoryBuild build) {
                    prog = build.fraction();
                } else if (bui instanceof Reconstructor.ReconstructorBuild buildr) {
                    prog = buildr.fraction();
                }

                if (prog > 0.0001f) {
                    tmpCol.set(Pal.darkerGray);
                    drawBarAndText(bui.x, bui.y + bui.block.size * 4 + 2, bui.block.size * 4, bui.team.color, prog, font);
                }
            }

            if (viewprogresbuild && bui instanceof ConstructBuild entity) {        // --- ЛОГИКА СТРОИТЕЛЬСТВА  ---
                float prog = entity.progress;
                if (prog > 0.0001f && prog < 1f) {
                    drawText(bui.x, bui.y, prog, Color.white, font);
                }
            }

            if (viewEfficiency) {
                EfficiencyFilter.Row row = EfficiencyFilter.Row.of(bui);
                if (row != null) drawEfficiency(bui, row, effMin, effMax, iconPos, font);
            }
        }

        endWorldText(font, ints);
    }

    /** Процент и значок проблемы над блоком - по матрице EfficiencyFilter. */
    private void drawEfficiency(Building bui, EfficiencyFilter.Row row, int effMin, int effMax, int iconPos, Font font){
        boolean textDrawn = false;

        if (EfficiencyFilter.on(row, EfficiencyFilter.Col.pct)) {
            float value = -1f;
            if (row.logistics) {
                // доля от максимальной пропускной способности; пустые не подписываем, иначе всё в "0%",
                // но забитые подписываем - это и есть затор
                float max = ThroughputTracker.maxRate(bui), rate = ThroughputTracker.rate(bui);
                if (max > 0f && (rate > 0f || ThroughputTracker.jammed(bui))) value = rate / max;
            } else {
                value = getSmoothEfficiency(bui);
            }

            // пороги отображения; верхний 100 значит "без ограничения", чтобы не прятать разгон ускорителем
            int pct = Math.round(value * 100);
            if (value >= 0f && pct >= effMin && (effMax >= 100 || pct <= effMax)) {
                if (value < 0.5f) tmpCol.set(Color.red).lerp(Color.orange, value * 2f);
                else if (value <= 1.02f) tmpCol.set(Color.orange).lerp(Color.green, (value - 0.5f) * 2f);
                else tmpCol.set(Color.green).lerp(Color.cyan, Math.min(1f, (value - 1f) / 1.5f)); // Голубой для > 100%

                drawText(bui.x, bui.y, value, tmpCol, font);
                textDrawn = true;
            }
        }

        EfficiencyFilter.Col problem = EfficiencyFilter.problem(bui, row);
        if (problem != null && EfficiencyFilter.on(row, problem)) {
            // размер как у ромбика статуса по F6 (BuildingComp.drawStatus): 5 у блоков от 2x2, 3.2 у 1x1
            float s = bui.block.size > 1 ? 5f : 3.2f, x, y = bui.y;
            if (bui.block.size >= 2 && iconPos > 0) {
                // у больших блоков - в выбранном углу: 1 слева снизу, 2 справа снизу, 3 слева сверху, 4 справа сверху
                float offset = bui.block.size * tilesize / 2f - s / 2f - 1f;
                x = bui.x + (iconPos % 2 == 0 ? offset : -offset);
                y = bui.y + (iconPos >= 3 ? offset : -offset);
            } else {
                // справа от процента (layout ещё хранит размеры подписи), а без процента - по центру блока
                x = textDrawn ? bui.x + layout.width / 2f + s / 2f + 0.5f : bui.x;
            }
            Draw.z(Layer.darkness + 1);
            Draw.color(problem.color());
            Draw.rect(problem.icon().getRegion(), x, y, s, s);
            Draw.reset();
        }
    }

    private void drawUnits() {
        if (!viewunitshealth && !viewunitseffects) return;

        Rect view = viewBounds();
        boolean ints = Fonts.outline.usesIntegerPositions();
        Font font = beginWorldText();

        for(Unit unit : Groups.unit) {
            if(!view.contains(unit.x, unit.y)) continue;

            if (viewunitshealth && unit.health < unit.maxHealth) {
                float prog = unit.health / unit.maxHealth;
                if (prog > 0.0001f) {
                    tmpCol.set(Color.white).lerp(Color.black, 1f - prog);
                    drawBarAndText(unit.x, unit.y - unit.hitSize + 4, unit.hitSize, unit.team.color, prog, font);
                }
            }
            if (viewunitseffects) {
                Bits applied = unit.statusBits();

                if(applied != null && !applied.isEmpty()){
                    Draw.z(Layer.darkness + 1);
                    Draw.alpha(0.9f);
                    int i = 0;
                    for(StatusEffect effect : content.statusEffects()){
                        if(applied.get(effect.id) && !effect.isHidden()){
                            Draw.rect(effect.uiIcon, unit.x + i * effect.uiIcon.width / 4f, unit.y);
                            i++;
                        }
                    }
                    Draw.color();
                }
            }
        }

        endWorldText(font, ints);
    }

    /** Полоска прогресса шириной 2*halfWidth на высоте y; фон полоски - tmpCol. */
    private void drawBarAndText(float x, float y, float halfWidth, Color teamColor, float prog, Font font) {
        Draw.z(Layer.darkness + 1);

        Draw.color(tmpCol);
        Lines.stroke(4);
        Lines.line(x - halfWidth, y, x + halfWidth, y);

        Draw.color(teamColor);
        Lines.stroke(2);
        Lines.line(x - halfWidth, y, x - halfWidth + halfWidth * 2 * prog, y);

        drawText(x, y + 6, prog, Color.white, font);
    }

    private void drawText(float x, float y, float prog, Color color, Font font) {
        Draw.z(Layer.darkness + 1);

        sb.setLength(0);
        sb.append(Math.round(prog * 100)).append("%");

        layout.setText(font, sb);
        font.setColor(color);
        font.draw(sb, x - layout.width / 2, y + layout.height / 2);

        Draw.reset();
    }
}
