package mindustry.client.fallen.miners;

import arc.Core;
import arc.Events;
import arc.math.Mathf;
import arc.math.geom.Vec2;
import arc.struct.IntMap;
import arc.struct.IntSeq;
import arc.struct.IntSet;
import arc.struct.ObjectMap;
import arc.struct.Seq;
import arc.util.Interval;
import arc.util.Log;
import arc.util.Strings;
import arc.util.Time;
import mindustry.Vars;
import mindustry.ai.ItemUnitStance;
import mindustry.ai.UnitCommand;
import mindustry.ai.UnitStance;
import mindustry.ai.types.CommandAI;
import mindustry.client.fallen.UnitCommandQueue;
import mindustry.content.Items;
import mindustry.content.UnitTypes;
import mindustry.game.EventType;
import mindustry.gen.Building;
import mindustry.gen.Groups;
import mindustry.gen.Unit;
import mindustry.type.Item;
import mindustry.type.UnitType;
import mindustry.world.Tile;
import mindustry.world.blocks.units.RepairTower;
import mindustry.world.blocks.units.RepairTurret;
import mindustry.world.meta.BlockFlag;

import static mindustry.Vars.player;

/**
 * ИИ управления майнерами (mono, poly, pulsar, mega, quasar) и строителями-nova.
 *
 * Архитектура:
 * 1) Единый конвейер ролей (ручные -> отход -> ремонт -> строители по доле -> ассист у игрока -> пул копки).
 * 2) Раз в 5 сек оценка запасов ядра (веса по гиперболе, кризис, критический кризис, сытость с гистерезисом).
 * 3) Глобальные квоты по ресурсам с учётом ограничений матрицы/mineTier (кризисные забирают приоритет).
 * 4) Расстановка с учётом реального времени рейса (перелёт + копка): медленные Quasar/Pulsar
 *    получают ближние жилы, быстрые Mega/Poly — дальние, с плавным обменом при появлении новых юнитов.
 */
public class MinersFDAI {

    // ================== НАСТРОЙКИ И СОСТОЯНИЕ ==================

    public static boolean autoMiningActive = false;
    public static boolean autoAssistBuild = false;
    public static boolean respectManualCommands = Core.settings.getBool("respmancommands", true);
    public static boolean allManualCommands = Core.settings.getBool("allmancommands", true);
    private static boolean wasAutoMiningActive = false;

    public static boolean mineMonos = true;
    public static boolean minePolys = false;
    public static boolean minePulss = true;
    public static boolean mineMegas = true;
    public static boolean mineQuazs = true;
    public static boolean autoHealMegas = false;

    // GL: which builder types help build near the player (from Morj's client)
    public static boolean assistBuildPoly = Core.settings.getBool("AIAssistPoly", true);
    public static boolean assistBuildPulsar = Core.settings.getBool("AIAssistPulsar", true);
    public static boolean assistBuildMega = Core.settings.getBool("AIAssistMega", true);
    public static boolean assistBuildQuasar = Core.settings.getBool("AIAssistQuasar", true);

    // GL: damaged miners fly to a repair point and come back (from Morj's client)
    public static boolean autoUnitRepair = Core.settings.getBool("fd-autoUnitRepair", true);
    public static float unitRepairGoHp = Core.settings.getFloat("fd-unitRepairGoHp", 0.5f);
    public static float unitRepairDoneHp = 0.98f;
    private static final IntSet healingUnits = new IntSet();
    /** Ore each healing unit was mining, to send it back to the same ore. */
    private static final IntMap<Item> healingItem = new IntMap<>();
    private static final Seq<Building> repairPads = new Seq<>();
    private static final Interval repairTimer = new Interval();

    /** name: Poly, Pulsar, Mega or Quasar. */
    public static void setAssistBuild(String name, boolean value){
        switch(name){
            case "Poly" -> assistBuildPoly = value;
            case "Pulsar" -> assistBuildPulsar = value;
            case "Mega" -> assistBuildMega = value;
            case "Quasar" -> assistBuildQuasar = value;
        }
        Core.settings.put("AIAssist" + name, value);
    }

    private static boolean isAssistBuilderType(UnitType type){
        if(type == UnitTypes.poly) return assistBuildPoly;
        if(type == UnitTypes.pulsar) return assistBuildPulsar;
        if(type == UnitTypes.mega) return assistBuildMega;
        if(type == UnitTypes.quasar) return assistBuildQuasar;
        return true;
    }
    public static boolean autoHealPolys = false;
    public static float autoHealDist = 50f;

    public static int minUnitsPerResource = Core.settings.getInt("fdmai-minper", 0);
    public static float crisisThreshold = Core.settings.getFloat("fdmai-crisis", 0.05f);
    public static float crisisCriticalThreshold = Core.settings.getFloat("fdmai-crisis2", 0.025f);
    public static float crisisThousands = Core.settings.getFloat("fdmai-crisisabs", 5f);
    public static float crisisCriticalThousands = Core.settings.getFloat("fdmai-crisisabs2", 2.5f);
    public static float fullCoreWeight = Core.settings.getFloat("fdmai-fullweight", 0.05f);

    public static float satietyFraction = Core.settings.getFloat("fdmai-sat", 0.85f);
    public static float satietyThousands = Core.settings.getFloat("fdmai-satabs", 100f);
    public static float satietyExitFactor = Core.settings.getFloat("fdmai-satexit", 0.7f);

    public enum FreedMode {
        mine("client.fdmami.freed.mine"),
        assist("client.fdmami.freed.assist"),
        park("client.fdmami.freed.park");

        public final String labelKey;

        FreedMode(String labelKey) {
            this.labelKey = labelKey;
        }

        public String label() {
            return Core.bundle.get(labelKey, name());
        }

        public FreedMode next() {
            FreedMode[] v = values();
            return v[(ordinal() + 1) % v.length];
        }
    }

    public static FreedMode freedMode = readFreedMode(Core.settings.getInt("fdmai-freed", 0));

    private static FreedMode readFreedMode(int ordinal) {
        FreedMode[] v = FreedMode.values();
        return ordinal >= 0 && ordinal < v.length ? v[ordinal] : v[0];
    }

    public static boolean oreSafetyEnabled = Core.settings.getBool("fdmai-oresafe", false);
    public static boolean miningHudEnabled = Core.settings.getBool("fdmai-hud", true);

    public static boolean autoNovaAssist = Core.settings.getBool("fdmai-nova", false);
    public static int novaAssistInterval = Core.settings.getInt("fdmai-nova-int", 5);

    public static int AIMiningUpdateTime = Core.settings.getInt("AIUpTime", 5);
    public static float AIHelpRad = Core.settings.getFloat("AIHelpRad", 50);
    public static boolean resetDisabledUnits = Core.settings.getBool("resetDisabledUnits", false);
    public static boolean resetMatrixOnWorldLoad = Core.settings.getBool("resetMatrixOnWorldLoad", false);

    public static int minAssignmentTime = Core.settings.getInt("fdmai-mintime", 25);
    public static float switchFraction = Core.settings.getFloat("fdmai-switchfrac", 0.2f);
    public static float crisisSwitchFraction = Core.settings.getFloat("fdmai-crisisfrac", 0.5f);
    public static float criticalSwitchFraction = Core.settings.getFloat("fdmai-critfrac", 0.5f);
    public static float crisisExitFactor = Core.settings.getFloat("fdmai-crisisexit", 1.5f);
    public static float criticalExitFactor = Core.settings.getFloat("fdmai-critexit", 1.5f);

    public static boolean crowdControl = Core.settings.getBool("fdmai-crowd", true);
    public static int crowdSlack = Math.max(1, Core.settings.getInt("fdmai-crowdslack", 2));

    // ================== КОНСТАНТЫ ==================

    private static final float ORE_CHECK_INTERVAL = 5f;
    private static final int QUOTA_TOLERANCE = 1;
    private static final float RETREAT_ARRIVE_DIST = 48f;
    private static final float RETREAT_EXPOSURE_SLACK = 32f;
    private static final float STUCK_NEAR_FACTOR = 2.5f;
    private static final long STUCK_TIME_MS = 4000;
    /** Примерный радиус прямого сброса руды в ядро без перелёта (в пикселях). */
    private static final float DIRECT_DEPOSIT_RADIUS = 220f;
    /** Минимальный выигрыш в шт/сек, ради которого делаем плавный обмен медленного юнита на быстрого. */
    private static final float MIN_SWAP_GAIN = 0.15f;

    // ================== МАТРИЦА РАЗРЕШЕНИЙ И ДОЛИ ==================

    public static final Item[] MINE_ITEMS = {
            Items.copper, Items.lead, Items.sand, Items.coal, Items.titanium, Items.scrap, Items.beryllium
    };
    public static final UnitType[] MINER_TYPES = {
            UnitTypes.mono, UnitTypes.poly, UnitTypes.pulsar, UnitTypes.mega, UnitTypes.quasar
    };
    private static final Item[] CORE_CRITICAL_ITEMS = {
            Items.copper, Items.lead, Items.titanium
    };

    private static final boolean[][] DEFAULT_PERMISSIONS = {
            // copper, lead, sand,  coal,  titan, scrap, berill
            {true, true, true, false, false, false, false}, // mono
            {true, true, true, true, false, false, false},  // poly
            {true, true, true, true, false, false, false},  // pulsar
            {true, true, true, true, true, false, false},   // mega
            {true, true, true, true, true, false, false},   // quasar
    };

    private static final ObjectMap<UnitType, ObjectMap<Item, Boolean>> minePermissions = new ObjectMap<>();
    private static boolean permissionsLoaded = false;

    public static final UnitType[] SHARE_TYPES = {
            UnitTypes.poly, UnitTypes.pulsar, UnitTypes.quasar, UnitTypes.mega
    };
    private static final ObjectMap<UnitType, Float> mineShare = new ObjectMap<>();
    private static boolean shareLoaded = false;

    private static String permKey(UnitType type, Item item) {
        return "fdai-perm-" + type.name + "-" + item.name;
    }

    private static void ensurePermissionsLoaded() {
        if (permissionsLoaded) return;
        for (int ti = 0; ti < MINER_TYPES.length; ti++) {
            UnitType type = MINER_TYPES[ti];
            ObjectMap<Item, Boolean> row = new ObjectMap<>();
            for (int ii = 0; ii < MINE_ITEMS.length; ii++) {
                Item item = MINE_ITEMS[ii];
                row.put(item, Core.settings.getBool(permKey(type, item), DEFAULT_PERMISSIONS[ti][ii]));
            }
            minePermissions.put(type, row);
        }
        permissionsLoaded = true;
    }

    public static boolean canMine(UnitType type, Item item) {
        ensurePermissionsLoaded();
        ObjectMap<Item, Boolean> row = minePermissions.get(type);
        return row != null && row.get(item, false);
    }

    public static void setCanMine(UnitType type, Item item, boolean value) {
        ensurePermissionsLoaded();
        ObjectMap<Item, Boolean> row = minePermissions.get(type);
        if (row == null) {
            row = new ObjectMap<>();
            minePermissions.put(type, row);
        }
        row.put(item, value);
        Core.settings.put(permKey(type, item), value);
        cachedAllEnabled.clear();
    }

    public static void resetPermissionsToDefaults() {
        for (int ti = 0; ti < MINER_TYPES.length; ti++) {
            for (int ii = 0; ii < MINE_ITEMS.length; ii++) {
                setCanMine(MINER_TYPES[ti], MINE_ITEMS[ii], DEFAULT_PERMISSIONS[ti][ii]);
            }
        }
        cachedAllEnabled.clear();
    }

    private static boolean anyManagedTypeCanMine(Item item) {
        for (UnitType t : MINER_TYPES) {
            if (isManagedMinerType(t) && canTypeMine(t, item)) return true;
        }
        return false;
    }

    private static String shareKey(UnitType type) {
        return "fdmai-share-" + type.name;
    }

    private static void loadShares() {
        for (UnitType type : SHARE_TYPES) {
            mineShare.put(type, Core.settings.getFloat(shareKey(type), 1f));
        }
        shareLoaded = true;
    }

    public static float getMineShare(UnitType type) {
        if (!shareLoaded) loadShares();
        Float v = mineShare.get(type);
        return v == null ? 1f : v;
    }

    public static void setMineShare(UnitType type, float value) {
        if (!shareLoaded) loadShares();
        mineShare.put(type, value);
        Core.settings.put(shareKey(type), value);
    }

    // ================== ВНУТРЕННЕЕ СОСТОЯНИЕ ==================

    private static final Interval miningTimer = new Interval();
    private static final Interval assistTimer = new Interval();
    private static final Interval novaAssistTimer = new Interval();
    private static final Interval panicTimer = new Interval();
    private static final Interval oreCheckTimer = new Interval();

    private static final ObjectMap<Item, Float> cachedItemWeights = new ObjectMap<>();
    private static final ObjectMap<Item, Float> cachedItemAmounts = new ObjectMap<>();
    private static final Seq<Item> cachedAllEnabled = new Seq<>();
    private static final Seq<Item> cachedGlobalCrisisItems = new Seq<>();
    private static final Seq<Item> cachedSaturatedItems = new Seq<>();
    private static boolean cachedIsGlobalCrisis = false;
    private static boolean cachedCriticalCrisis = false;
    private static float cachedCrisisLimit = 1f;
    private static float cachedCriticalLimit = 1f;
    private static float cachedSatietyLimit = 1f;

    private static final IntMap<UnitCommand> lastAiCommand = new IntMap<>();
    private static final IntSet manualUnits = new IntSet();
    private static final IntSet assistingUnits = new IntSet();
    private static final IntMap<Long> assignedAt = new IntMap<>();
    private static final IntMap<Vec2> retreating = new IntMap<>();
    private static final IntMap<Long> notMiningSince = new IntMap<>();
    private static final ObjectMap<UnitType, IntSeq> roleBuilders = new ObjectMap<>();
    private static final IntSet freedUnits = new IntSet();

    private static void forgetUnit(int id) {
        healingUnits.remove(id);
        healingItem.remove(id);
        lastAiCommand.remove(id);
        manualUnits.remove(id);
        assistingUnits.remove(id);
        assignedAt.remove(id);
        retreating.remove(id);
        notMiningSince.remove(id);
        freedUnits.remove(id);
    }

    private static void resetWorldState() {
        autoMiningActive = false;
        wasAutoMiningActive = false;
        manualUnits.clear();
        assistingUnits.clear();
        lastAiCommand.clear();
        assignedAt.clear();
        retreating.clear();
        notMiningSince.clear();
        cachedAllEnabled.clear();
        cachedItemWeights.clear();
        cachedItemAmounts.clear();
        cachedGlobalCrisisItems.clear();
        cachedSaturatedItems.clear();
        cachedIsGlobalCrisis = false;
        cachedCriticalCrisis = false;
        cachedCrisisLimit = 1f;
        cachedCriticalLimit = 1f;
        cachedSatietyLimit = 1f;
        freedUnits.clear();
        roleBuilders.clear();
        healingUnits.clear();
        healingItem.clear();
        autoHealMegas = false;
        autoHealPolys = false;
    }

    // ================== ЖИЗНЕННЫЙ ЦИКЛ ==================

    public static void init() {
        ensurePermissionsLoaded();

        Events.on(EventType.WorldLoadEvent.class, e -> {
            resetWorldState();
            if (resetMatrixOnWorldLoad) resetPermissionsToDefaults();
            OreSafety.scan();
            OreSafety.refreshThreat(true);
        });

        Events.on(EventType.UnitDestroyEvent.class, e -> {
            if (e.unit != null) forgetUnit(e.unit.id);
        });

        Events.run(EventType.Trigger.update, () -> {
            if (Vars.state.isMenu()) return;

            // 1. Быстрый чек паники (4 раза/сек)
            if (autoMiningActive && oreSafetyEnabled) {
                if (panicTimer.get(15f)) handleEmergencyPanicRetreat();
            } else {
                retreating.clear();
            }

            // 2. Первый запуск при включении автокопки
            if (autoMiningActive && !wasAutoMiningActive) {
                startMiningSession();
            } else if (!autoMiningActive) {
                wasAutoMiningActive = false;
                return;
            }

            // GL: повреждённые юниты летят к ремонтной точке
            if (repairTimer.get(60f)) {
                if (autoUnitRepair) handleUnitRepair();
                else if (healingUnits.notEmpty()) releaseHealing(null);
            }

            // 3. Возврат из ближнего ассиста при его выключении
            if (!autoAssistBuild && assistingUnits.notEmpty()) {
                returnAllAssistingUnits();
            }

            // 4. Ассист стройки рядом с игроком
            if (autoAssistBuild && assistTimer.get(60f)) {
                handleAssistNearPlayer();
            }

            // 5. Ассист Nova
            if (autoNovaAssist && novaAssistTimer.get(novaAssistInterval * 60f)) {
                handleNovaAssist();
            }

            // 6. Плановый пересчёт ролей, квот и расстановки
            if (miningTimer.get(AIMiningUpdateTime * 60f)) {
                runMiningCycle();
            }
        });
    }

    private static void startMiningSession() {
        IntSeq toTakeOver = new IntSeq();
        for (Unit u : Groups.unit) {
            if (u.team != player.team() || !u.isCommandable() || !isManagedMinerType(u.type)) continue;
            toTakeOver.add(u.id);
            forgetUnit(u.id);
        }
        if (toTakeOver.size > 0) sendMineAuto(toTakeOver.toArray());

        wasAutoMiningActive = true;
        miningTimer.clear();
        assistTimer.clear();
        novaAssistTimer.clear();
        panicTimer.clear();
        oreCheckTimer.clear();
        cachedAllEnabled.clear();

        runMiningCycle();
    }

    private static void returnAllAssistingUnits() {
        IntSeq back = new IntSeq();
        assistingUnits.each(id -> {
            if (Groups.unit.getByID(id) != null) back.add(id);
        });
        if (back.size > 0) sendMineAuto(back.toArray());
        assistingUnits.clear();
    }

    // ================== 1. ЭКСТРЕННЫЙ ОТВОД И АССИСТ ==================

    private static void handleEmergencyPanicRetreat() {
        ObjectMap<Building, IntSeq> retreatGroups = new ObjectMap<>();

        for (Unit u : Groups.unit) {
            if (u.team != player.team() || !u.isCommandable() || !isManagedMinerType(u.type)) continue;
            if (manualUnits.contains(u.id) || healingUnits.contains(u.id)) continue;

            boolean inDanger = OreSafety.isThreatened(u.x, u.y);
            Vec2 target = retreating.get(u.id);
            if (target != null) {
                boolean moving = u.controller() instanceof CommandAI cai && cai.command == UnitCommand.moveCommand;
                if (inDanger && moving && !u.within(target.x, target.y, RETREAT_ARRIVE_DIST)) continue;
                retreating.remove(u.id);
            }
            if (!inDanger) continue;

            Vec2 escape = OreSafety.escapePoint(u.x, u.y);
            float escapeExp = escape != null ? OreSafety.exposure(u.x, u.y, escape.x, escape.y) : Float.MAX_VALUE;

            Building bestCore = null;
            float bestExp = Float.MAX_VALUE;
            for (Building c : player.team().cores()) {
                if (OreSafety.isThreatened(c.x, c.y)) continue;
                float exp = OreSafety.exposure(u.x, u.y, c.x, c.y);
                if (exp < bestExp) {
                    bestExp = exp;
                    bestCore = c;
                }
            }

            if (bestCore != null && bestExp <= escapeExp + RETREAT_EXPOSURE_SLACK) {
                IntSeq g = retreatGroups.get(bestCore);
                if (g == null) {
                    g = new IntSeq();
                    retreatGroups.put(bestCore, g);
                }
                g.add(u.id);
                retreating.put(u.id, new Vec2(bestCore.x, bestCore.y));
            } else if (escape != null) {
                sendRetreat(new int[]{u.id}, escape);
                retreating.put(u.id, escape);
            }
        }

        for (var entry : retreatGroups.entries()) {
            sendRetreat(entry.value.toArray(), new Vec2(entry.key.x, entry.key.y));
        }
    }

    private static void handleAssistNearPlayer() {
        if (player.unit() == null) return;

        float px = player.x, py = player.y;
        // В любом глобальном кризисе не отрываем юнитов на помощь игроку — уже помогавшие вернутся к руде.
        boolean buildingNearby = !cachedIsGlobalCrisis
                && isPlayerBuilding()
                && !(oreSafetyEnabled && OreSafety.isThreatened(px, py));
        float radiusPx = AIHelpRad * 8f;

        IntSeq toAssist = new IntSeq();
        IntSeq toReturn = new IntSeq();

        for (Unit u : Groups.unit) {
            if (u.team != player.team() || !u.isCommandable() || u.type.buildSpeed <= 0f) continue;
            if (!isManagedMinerType(u.type) || manualUnits.contains(u.id) || retreating.containsKey(u.id) || healingUnits.contains(u.id)) continue;

            IntSeq role = roleBuilders.get(u.type);
            if (role != null && role.contains(u.id)) continue;
            if (freedUnits.contains(u.id)) continue;
            if (u.controller() instanceof CommandAI rep && rep.command == UnitCommand.repairCommand) continue;

            boolean inRange = u.dst(px, py) <= radiusPx;
            boolean isAssist = u.controller() instanceof CommandAI cai && cai.command == UnitCommand.assistCommand;

            if (buildingNearby && inRange && isAssistBuilderType(u.type)) {
                if (!isAssist) toAssist.add(u.id);
                assistingUnits.add(u.id);
            } else if (assistingUnits.contains(u.id) || isAssist) {
                toReturn.add(u.id);
                assistingUnits.remove(u.id);
            }
        }

        if (toAssist.size > 0) sendAssist(toAssist.toArray(), false);
        if (toReturn.size > 0) sendMineAuto(toReturn.toArray());
    }

    private static void handleNovaAssist() {
        if (player.unit() == null) return;

        IntSeq toAssist = new IntSeq();
        for (Unit u : Groups.unit) {
            if (u.team != player.team() || u.type != UnitTypes.nova || !u.isCommandable()) continue;
            if (u.controller() instanceof CommandAI cai && cai.command == UnitCommand.assistCommand
                    && cai.hasStance(UnitStance.boost)) continue;
            toAssist.add(u.id);
        }
        if (toAssist.size > 0) sendAssist(toAssist.toArray(), true);
    }

    // ================== 2. ОЦЕНКА РУД ЯДРА ==================

    private static void refreshCoreState(Building core) {
        if (!oreCheckTimer.get(ORE_CHECK_INTERVAL * 60f) && !cachedAllEnabled.isEmpty()) return;

        cachedAllEnabled.clear();
        for (Item it : MINE_ITEMS) {
            if (anyManagedTypeCanMine(it) && OreSafety.itemAvailable(it, oreSafetyEnabled)) {
                cachedAllEnabled.add(it);
            }
        }

        int capacity = Math.max(1, core.core().storageCapacity);
        cachedCrisisLimit = Math.max(1f, Math.min(capacity * crisisThreshold, crisisThousands * 1000f));
        cachedCriticalLimit = Math.max(1f, Math.min(capacity * crisisCriticalThreshold, crisisCriticalThousands * 1000f));

        cachedItemWeights.clear();
        cachedItemAmounts.clear();
        for (Item it : cachedAllEnabled) {
            float amount = core.items.get(it);
            cachedItemAmounts.put(it, amount);
            float weight = Math.max(fullCoreWeight, cachedCrisisLimit / (cachedCrisisLimit + amount));
            if (amount < cachedCrisisLimit) weight *= 5f;
            cachedItemWeights.put(it, weight);
        }

        // Кризис с гистерезисом
        Seq<Item> prevCrisis = cachedGlobalCrisisItems.copy();
        boolean wasCritical = cachedCriticalCrisis;
        cachedGlobalCrisisItems.clear();
        boolean criticalCoreCrisis = false;

        for (Item it : CORE_CRITICAL_ITEMS) {
            if (!cachedAllEnabled.contains(it)) continue;
            float amount = cachedItemAmounts.get(it, 0f);
            float limit = cachedCriticalLimit * (wasCritical && prevCrisis.contains(it) ? criticalExitFactor : 1f);
            if (amount < limit) {
                cachedGlobalCrisisItems.add(it);
                criticalCoreCrisis = true;
            }
        }

        if (!criticalCoreCrisis) {
            for (Item it : cachedAllEnabled) {
                float amount = cachedItemAmounts.get(it, 0f);
                float limit = cachedCrisisLimit * (!wasCritical && prevCrisis.contains(it) ? crisisExitFactor : 1f);
                if (amount < limit) cachedGlobalCrisisItems.add(it);
            }
        }

        cachedCriticalCrisis = criticalCoreCrisis;
        cachedIsGlobalCrisis = !cachedGlobalCrisisItems.isEmpty();

        // Сытость с гистерезисом
        cachedSatietyLimit = Math.max(cachedCrisisLimit * 2f,
                Math.min(capacity * satietyFraction, satietyThousands * 1000f));
        Seq<Item> prevSaturated = cachedSaturatedItems.copy();
        cachedSaturatedItems.clear();
        for (Item it : cachedAllEnabled) {
            float amount = cachedItemAmounts.get(it, 0f);
            float limit = cachedSatietyLimit * (prevSaturated.contains(it) ? satietyExitFactor : 1f);
            if (amount >= limit) {
                cachedSaturatedItems.add(it);
                cachedItemWeights.put(it, 0f);
            }
        }
    }

    // ================== 3. ГЛАВНЫЙ ЦИКЛ РАСПРЕДЕЛЕНИЯ ==================

    private static void runMiningCycle() {
        if (player.unit() == null) return;
        Building core = player.unit().closestCore();
        if (core == null) core = player.team().core();
        if (core == null) return;

        OreSafety.refreshThreat(true);
        refreshCoreState(core);

        if (cachedAllEnabled.isEmpty()) {
            Log.warn("No available ores! oreSafetyEnabled=" + oreSafetyEnabled + ", clusters=" + OreSafety.clusters.size);
            return;
        }

        boolean needsRepair = hasDamagedBuildingsNearCores();

        // --- Шаг 1: Классификация юнитов ---
        IntSeq toReleaseAsAssist = new IntSeq();
        IntSeq toReleaseAsMine = new IntSeq();
        IntSeq toForceRestore = new IntSeq();
        IntSeq toRepair = new IntSeq();
        ObjectMap<UnitType, Seq<Unit>> byType = new ObjectMap<>();

        int megaCounter = 0, polyCounter = 0;
        for (Unit u : Groups.unit) {
            if (u.team != player.team() || !u.isCommandable()) continue;

            if (!isManagedMinerType(u.type)) {
                if (lastAiCommand.containsKey(u.id)) {
                    if (u.type == UnitTypes.poly) toReleaseAsAssist.add(u.id);
                    else toReleaseAsMine.add(u.id);
                    lastAiCommand.remove(u.id);
                }
                continue;
            }

            if (checkManualOverride(u, toForceRestore)) continue;
            if (manualUnits.contains(u.id) || assistingUnits.contains(u.id) || retreating.containsKey(u.id) || healingUnits.contains(u.id)) continue;

            if (u.type == UnitTypes.mega) {
                megaCounter++;
                if (autoHealMegas && needsRepair && (!cachedIsGlobalCrisis || megaCounter % 2 == 0)) {
                    if (!isCommand(u, UnitCommand.repairCommand)) toRepair.add(u.id);
                    continue;
                }
            } else if (u.type == UnitTypes.poly) {
                polyCounter++;
                if (autoHealPolys && needsRepair && (!cachedIsGlobalCrisis || polyCounter % 2 == 0)) {
                    if (!isCommand(u, UnitCommand.repairCommand)) toRepair.add(u.id);
                    continue;
                }
            }

            if (u.type.mineTier > 0) {
                Seq<Unit> g = byType.get(u.type);
                if (g == null) {
                    g = new Seq<>();
                    byType.put(u.type, g);
                }
                g.add(u);
            }
        }

        // Отправка сервисных команд
        if (resetDisabledUnits) {
            if (toReleaseAsAssist.size > 0) sendAssist(toReleaseAsAssist.toArray(), false);
            if (toReleaseAsMine.size > 0) sendMineAuto(toReleaseAsMine.toArray());
        }
        if (toForceRestore.size > 0) sendMineAuto(toForceRestore.toArray());
        if (toRepair.size > 0) sendRepair(toRepair.toArray());

        // --- Шаг 2: Отбор постоянных строителей (доля копки) и формирование единого пула майнеров ---
        roleBuilders.clear();
        for (UnitType t : MINER_TYPES) roleBuilders.put(t, new IntSeq());

        IntSeq toBuild = new IntSeq();
        Seq<Unit> minerPool = new Seq<>();

        for (var entry : byType.entries()) {
            UnitType type = entry.key;
            Seq<Unit> group = entry.value;

            IntSeq builders = new IntSeq();
            if (!cachedIsGlobalCrisis) {
                float share = getMineShare(type);
                if (share < 1f) {
                    group.sort((a, b) -> Integer.compare(a.id, b.id));
                    int minersCount = (int) Math.floor(group.size * share);
                    while (group.size > minersCount) builders.add(group.pop().id);
                }
            }
            roleBuilders.put(type, builders);
            toBuild.addAll(builders);
            minerPool.addAll(group);
        }

        if (toBuild.size > 0) sendAssist(toBuild.toArray(), false);
        freedUnits.clear();
        if (minerPool.isEmpty()) return;

        // --- Шаг 3: Анти-толпа по жилам ---
        final IntMap<Integer> roomLeft = new IntMap<>();
        final ObjectMap<Building, ObjectMap<Item, Tile>> oreCache = new ObjectMap<>();
        final IntSet stuckUnits = new IntSet();
        final IntSet overflowUnits = new IntSet();
        if (crowdControl) {
            evaluateCrowd(minerPool, roomLeft, oreCache, stuckUnits, overflowUnits);
        }

        // --- Шаг 4: Глобальные квоты по ресурсам ---
        ObjectMap<Item, Integer> quotas = computeGlobalQuotas(minerPool);

        // --- Шаг 5: Липкость, назначение свободных, перебалансировка и плавный обмен ---
        assignMinerPool(minerPool, quotas, roomLeft, oreCache, overflowUnits);
    }

    private static boolean hasDamagedBuildingsNearCores() {
        if (!autoHealMegas && !autoHealPolys) return false;
        float healDistPx = autoHealDist * 8f;
        for (Building ncore : player.team().cores()) {
            if (ncore == null) continue;
            for (Building b : Vars.indexer.getDamaged(player.team())) {
                if (!b.within(ncore, healDistPx)) continue;
                if (oreSafetyEnabled && OreSafety.isThreatened(b.x, b.y)) continue;
                return true;
            }
        }
        return false;
    }

    private static boolean checkManualOverride(Unit u, IntSeq toForceRestore) {
        if (!respectManualCommands || !(u.controller() instanceof CommandAI cai)) return false;
        UnitCommand current = cai.command;
        UnitCommand expected = lastAiCommand.get(u.id);
        if (current != UnitCommand.mineCommand && expected != null && current != expected) {
            if (current != UnitCommand.repairCommand && current != UnitCommand.assistCommand) {
                String cmdr = u.lastCommanded != null ? Strings.stripColors(u.lastCommanded) : "";
                String myName = Strings.stripColors(Vars.player.name);
                if (cmdr.equals(myName) || allManualCommands) {
                    manualUnits.add(u.id);
                    return true;
                } else {
                    toForceRestore.add(u.id);
                    manualUnits.remove(u.id);
                }
            }
        }
        return false;
    }

    private static boolean isCommand(Unit u, UnitCommand cmd) {
        return u.controller() instanceof CommandAI cai && cai.command == cmd;
    }

    // ================== АНТИ-ТОЛПА ==================

    private static void evaluateCrowd(
            Seq<Unit> minerPool,
            IntMap<Integer> roomLeft,
            ObjectMap<Building, ObjectMap<Item, Tile>> oreCache,
            IntSet stuckUnits,
            IntSet overflowUnits) {
        long nowMs = Time.millis();
        ObjectMap<Tile, Seq<Unit>> onOre = new ObjectMap<>();

        for (Unit u : minerPool) {
            Item cur = currentMinedItem(u);
            Tile ore = cur == null ? null : predictOre(unitCore(u), cur, oreCache);
            if (ore == null || u.stack.amount >= u.type.itemCapacity) {
                notMiningSince.remove(u.id);
                continue;
            }

            Seq<Unit> here = onOre.get(ore);
            if (here == null) {
                here = new Seq<>();
                onOre.put(ore, here);
            }
            here.add(u);

            boolean idleNearOre = u.mineTile == null
                    && u.within(ore, u.type.mineRange * STUCK_NEAR_FACTOR);
            if (!idleNearOre) {
                notMiningSince.remove(u.id);
                continue;
            }
            long since = notMiningSince.get(u.id, nowMs);
            notMiningSince.put(u.id, since);
            if (nowMs - since >= STUCK_TIME_MS) stuckUnits.add(u.id);
        }

        for (var entry : onOre.entries()) {
            Tile ore = entry.key;
            int pack = ore.pos();
            Seq<Unit> here = entry.value;

            final IntSet diggingHere = new IntSet();
            boolean hasStuck = false;
            for (Unit u : here) {
                if (u.mineTile != null && u.mineTile.pos() == pack) diggingHere.add(u.id);
                if (stuckUnits.contains(u.id)) hasStuck = true;
            }

            // Пока к точке никто не долетел и не застрял, даём стартовый буфер, чтобы дальние
            // пустые жилы (например, титан) не обрезались до crowdSlack = 2.
            int tolerated = (diggingHere.isEmpty() && !hasStuck)
                    ? Math.max(crowdSlack, 8)
                    : (diggingHere.size + crowdSlack);

            here.sort((a, b) -> {
                int c = Boolean.compare(diggingHere.contains(b.id), diggingHere.contains(a.id));
                return c != 0 ? c : Long.compare(assignedAt.get(a.id, 0L), assignedAt.get(b.id, 0L));
            });

            int taken = 0;
            for (Unit u : here) {
                if (diggingHere.contains(u.id) || taken < tolerated) {
                    taken++;
                    continue;
                }
                if (stuckUnits.contains(u.id)) overflowUnits.add(u.id);
                else taken++;
            }
            roomLeft.put(pack, Math.max(0, tolerated - taken));
        }
    }

    // ================== ГЛОБАЛЬНЫЕ КВОТЫ ==================

    private static ObjectMap<Item, Integer> computeGlobalQuotas(Seq<Unit> minerPool) {
        ObjectMap<Item, Integer> quotas = new ObjectMap<>();
        for (Item it : cachedAllEnabled) quotas.put(it, 0);

        // Сколько живых юнитов могут копать каждый ресурс
        ObjectMap<Item, Integer> maxCap = new ObjectMap<>();
        for (Item it : cachedAllEnabled) {
            int cap = 0;
            for (Unit u : minerPool) {
                if (canTypeMine(u.type, it)) cap++;
            }
            maxCap.put(it, cap);
        }

        if (cachedIsGlobalCrisis) {
            // 1) Юниты, способные копать кризисные руды, делятся только между ними.
            int crisisCap = 0;
            Seq<Unit> nonCrisisUnits = new Seq<>();
            for (Unit u : minerPool) {
                if (canMineAny(u.type, cachedGlobalCrisisItems)) crisisCap++;
                else nonCrisisUnits.add(u);
            }

            Seq<Item> activeCrisis = cachedGlobalCrisisItems.select(it -> maxCap.get(it, 0) > 0);
            if (!activeCrisis.isEmpty() && crisisCap > 0) {
                distributeCrisis(quotas, activeCrisis, crisisCap, maxCap);
            }

            // 2) Типы, не достающие до кризисной руды (например, poly/mono при критическом титане),
            //    закрывают не-сытые доступные им руды (предпочитая голодные < cachedCrisisLimit).
            if (!nonCrisisUnits.isEmpty()) {
                Seq<Item> restItems = new Seq<>();
                for (Item it : cachedAllEnabled) {
                    if (cachedSaturatedItems.contains(it) || activeCrisis.contains(it)) continue;
                    boolean anyCan = false;
                    for (Unit u : nonCrisisUnits) {
                        if (canTypeMine(u.type, it)) {
                            anyCan = true;
                            break;
                        }
                    }
                    if (anyCan) restItems.add(it);
                }
                if (!restItems.isEmpty()) {
                    Seq<Item> hungry = restItems.select(it -> cachedItemAmounts.get(it, 0f) < cachedCrisisLimit);
                    Seq<Item> pool = hungry.isEmpty() ? restItems : hungry;
                    distributeWeighted(quotas, pool, nonCrisisUnits, false);
                } else if (freedMode == FreedMode.mine) {
                    // Кризисную руду эти юниты не копают, а остальные их руды сытые —
                    // распределяем равномерно по доступным им рудам вместо ванильного mineAuto.
                    Seq<Item> availRest = new Seq<>();
                    for (Item it : cachedAllEnabled) {
                        if (!activeCrisis.contains(it) && anyCanMine(nonCrisisUnits, it)) availRest.add(it);
                    }
                    if (!availRest.isEmpty()) distributeEvenly(quotas, availRest, nonCrisisUnits);
                }
            }
        } else {
            Seq<Item> nonSaturated = cachedAllEnabled.select(it -> !cachedSaturatedItems.contains(it) && maxCap.get(it, 0) > 0);
            if (!nonSaturated.isEmpty()) {
                distributeWeighted(quotas, nonSaturated, minerPool, true);
                if (freedMode == FreedMode.mine) {
                    Seq<Unit> leftOut = minerPool.select(u -> !canMineAny(u.type, nonSaturated));
                    if (!leftOut.isEmpty()) {
                        Seq<Item> fallbackItems = cachedAllEnabled.select(it -> cachedSaturatedItems.contains(it));
                        if (!fallbackItems.isEmpty()) distributeEvenly(quotas, fallbackItems, leftOut);
                    }
                }
            } else if (freedMode == FreedMode.mine) {
                Seq<Item> avail = cachedAllEnabled.select(it -> maxCap.get(it, 0) > 0);
                if (!avail.isEmpty()) distributeEvenly(quotas, avail, minerPool);
            }
        }

        return quotas;
    }

    private static void distributeCrisis(
            ObjectMap<Item, Integer> quotas,
            Seq<Item> crisisItems,
            int totalUnits,
            ObjectMap<Item, Integer> maxCap) {
        int assigned = 0;
        int base = totalUnits / crisisItems.size;
        int rem = totalUnits % crisisItems.size;

        for (int i = 0; i < crisisItems.size; i++) {
            Item it = crisisItems.get(i);
            int q = base + (i < rem ? 1 : 0);
            if (cachedItemAmounts.get(it, 0f) < cachedCriticalLimit) q += 1;
            q = Math.min(q, maxCap.get(it, 0));
            quotas.put(it, q);
            assigned += q;
        }

        while (assigned > totalUnits) {
            Item toReduce = crisisItems.max(it -> {
                int q = quotas.get(it, 0);
                return q <= 0 ? -1f : (float) q / cachedItemWeights.get(it, fullCoreWeight);
            });
            if (toReduce == null || quotas.get(toReduce, 0) <= 0) break;
            quotas.put(toReduce, quotas.get(toReduce, 0) - 1);
            assigned--;
        }

        while (assigned < totalUnits) {
            Item toBoost = null;
            float bestW = -1f;
            for (Item it : crisisItems) {
                int q = quotas.get(it, 0);
                if (q >= maxCap.get(it, 0)) continue;
                float w = cachedItemWeights.get(it, fullCoreWeight);
                if (w > bestW) {
                    bestW = w;
                    toBoost = it;
                }
            }
            if (toBoost == null) break;
            quotas.put(toBoost, quotas.get(toBoost, 0) + 1);
            assigned++;
        }
    }
    private static void distributeEvenly(ObjectMap<Item, Integer> quotas, Seq<Item> items, Seq<Unit> pool) {
        ObjectMap<Item, Integer> localCap = new ObjectMap<>();
        int assignable = 0;
        for (Unit u : pool) {
            if (canMineAny(u.type, items)) assignable++;
        }
        if (assignable == 0) return;

        for (Item it : items) {
            int cap = 0;
            for (Unit u : pool) {
                if (canTypeMine(u.type, it)) cap++;
            }
            localCap.put(it, cap);
        }

        int assigned = 0;
        int base = assignable / items.size;
        int rem = assignable % items.size;
        for (int i = 0; i < items.size; i++) {
            Item it = items.get(i);
            int q = Math.min(base + (i < rem ? 1 : 0), localCap.get(it, 0));
            quotas.put(it, quotas.get(it, 0) + q);
            assigned += q;
        }

        while (assigned < assignable) {
            Item toBoost = null;
            int minQ = Integer.MAX_VALUE;
            for (Item it : items) {
                int q = quotas.get(it, 0);
                if (q >= localCap.get(it, 0)) continue;
                if (q < minQ) {
                    minQ = q;
                    toBoost = it;
                }
            }
            if (toBoost == null) break;
            quotas.put(toBoost, quotas.get(toBoost, 0) + 1);
            assigned++;
        }
    }

    private static void distributeWeighted(
            ObjectMap<Item, Integer> quotas,
            Seq<Item> items,
            Seq<Unit> pool,
            boolean applyMinQuota) {
        // Реальный потолок по каждому ресурсу среди переданного пула юнитов
        ObjectMap<Item, Integer> localCap = new ObjectMap<>();
        int assignableUnits = 0;
        for (Unit u : pool) {
            if (canMineAny(u.type, items)) assignableUnits++;
        }
        if (assignableUnits == 0) return;

        float totalW = 0f;
        for (Item it : items) {
            int cap = 0;
            for (Unit u : pool) {
                if (canTypeMine(u.type, it)) cap++;
            }
            localCap.put(it, cap);
            totalW += cachedItemWeights.get(it, fullCoreWeight);
        }
        if (totalW <= 0f) return;

        int assigned = 0;
        for (Item it : items) {
            int cap = localCap.get(it, 0);
            float w = cachedItemWeights.get(it, fullCoreWeight);
            int q = Math.round((w / totalW) * assignableUnits);
            if (applyMinQuota) q = Math.max(minUnitsPerResource, q);
            q = Math.min(q, cap);
            int next = quotas.get(it, 0) + q;
            quotas.put(it, next);
            assigned += q;
        }

        while (assigned > assignableUnits) {
            Item toReduce = items.max(it -> {
                int q = quotas.get(it, 0);
                return q <= 0 ? -1f : (float) q / cachedItemWeights.get(it, fullCoreWeight);
            });
            if (toReduce == null || quotas.get(toReduce, 0) <= 0) break;
            quotas.put(toReduce, quotas.get(toReduce, 0) - 1);
            assigned--;
        }

        while (assigned < assignableUnits) {
            Item toBoost = null;
            float bestW = -1f;
            for (Item it : items) {
                int q = quotas.get(it, 0);
                if (q >= localCap.get(it, 0)) continue;
                float w = cachedItemWeights.get(it, fullCoreWeight);
                if (w > bestW) {
                    bestW = w;
                    toBoost = it;
                }
            }
            if (toBoost == null) break;
            quotas.put(toBoost, quotas.get(toBoost, 0) + 1);
            assigned++;
        }
    }

    // ================== 5. РАССТАНОВКА И ПЛАВНАЯ ЗАМЕНА ==================

    private static void assignMinerPool(
            Seq<Unit> minerPool,
            ObjectMap<Item, Integer> quotas,
            IntMap<Integer> roomLeft,
            ObjectMap<Building, ObjectMap<Item, Tile>> oreCache,
            IntSet overflowUnits) {

        long minAssignmentMs = minAssignmentTime * 1000L;
        long now = Time.millis();

        // Разрешённые для удержания/назначения руды для каждого юнита
        ObjectMap<Unit, Seq<Item>> unitSticky = new ObjectMap<>();
        ObjectMap<Item, Seq<Unit>> miners = new ObjectMap<>();
        for (Item it : cachedAllEnabled) miners.put(it, new Seq<>());
        Seq<Unit> freeUnits = new Seq<>();

        for (Unit u : minerPool) {
            Seq<Item> sticky = validItemsFor(u);
            unitSticky.put(u, sticky);

            Item cur = currentMinedItem(u);
            boolean liveOre = cur != null && sticky.contains(cur);
            boolean settled = liveOre && (now - assignedAt.get(u.id, 0L) < minAssignmentMs);
            boolean good = liveOre && isSafeFor(u, cur);

            boolean overflow = overflowUnits.contains(u.id);
            if (overflow) {
                // Снимаем избыток только если есть другая безопасная руда со свободным местом —
                // иначе при толпе на всех жилах юниты будут бесконечно прыгать по кругу и спамить пакетами.
                boolean hasBetterRoom = false;
                for (Item it : sticky) {
                    if (it != cur && isSafeFor(u, it) && hasRoom(u, it, roomLeft, oreCache)) {
                        hasBetterRoom = true;
                        break;
                    }
                }
                if (!hasBetterRoom) overflow = false;
            }

            if ((good || settled) && !overflow) {
                miners.get(cur).add(u);
            } else {
                freeUnits.add(u);
            }
        }

        ObjectMap<Item, Integer> deficit = new ObjectMap<>();
        for (Item it : cachedAllEnabled) {
            deficit.put(it, quotas.get(it, 0) - miners.get(it).size);
        }

        ObjectMap<Item, IntSeq> toBatchSend = new ObjectMap<>();
        IntSeq toFree = new IntSeq();
        IntSet reassigned = new IntSet();

        // --- A) Назначаем свободных в порядке Mono -> Quasar -> Pulsar -> Poly -> Mega ---
        freeUnits.sort((a, b) -> {
            int c = Integer.compare(assignOrder(a.type), assignOrder(b.type));
            return c != 0 ? c : Integer.compare(a.id, b.id);
        });

        for (Unit u : freeUnits) {
            Seq<Item> sticky = unitSticky.get(u);
            if (sticky.isEmpty()) {
                freedUnits.add(u.id);
                toFree.add(u.id);
                continue;
            }
            Seq<Item> candidates = sticky.select(it -> isSafeFor(u, it));

            // Запасной выход для кризиса, если кризисная руда простреливается у этого ядра
            if (candidates.isEmpty() && cachedIsGlobalCrisis) {
                candidates = cachedAllEnabled.select(it -> canTypeMine(u.type, it)
                        && !cachedSaturatedItems.contains(it) && isSafeFor(u, it));
            }
            if (candidates.isEmpty()) continue;

            if (crowdControl) {
                Seq<Item> room = candidates.select(it -> hasRoom(u, it, roomLeft, oreCache));
                if (room.isEmpty() && cachedIsGlobalCrisis) {
                    room = cachedAllEnabled.select(it -> canTypeMine(u.type, it)
                            && !cachedSaturatedItems.contains(it) && isSafeFor(u, it)
                            && hasRoom(u, it, roomLeft, oreCache));
                }
                if (!room.isEmpty()) candidates = room;
            }

            Building uCore = unitCore(u);
            Item dst = pickBestTarget(u.type, uCore, candidates, deficit, oreCache);
            if (dst == null) {
                Seq<Item> nonSat = candidates.select(it -> !cachedSaturatedItems.contains(it));
                if (nonSat.isEmpty() && freedMode == FreedMode.mine) {
                    nonSat = candidates;
                }
                dst = pickFallbackTarget(u.type, uCore, nonSat, oreCache);
                if (dst == null) {
                    freedUnits.add(u.id);
                    toFree.add(u.id);
                    continue;
                }
            }

            deficit.put(dst, deficit.get(dst, 0) - 1);
            if (crowdControl) occupy(u, dst, roomLeft, oreCache);
            reassigned.add(u.id);
            addToBatch(toBatchSend, dst, u);
        }

        // --- B) Перебалансировка с перекопанных руд на недобранные ---
        int tolerance = cachedIsGlobalCrisis ? 0 : QUOTA_TOLERANCE;
        float crisisFrac = cachedCriticalCrisis ? criticalSwitchFraction : crisisSwitchFraction;
        float fraction = cachedIsGlobalCrisis ? Math.max(switchFraction, crisisFrac) : switchFraction;
        int budget = Math.max(1, Mathf.ceil(minerPool.size * fraction));

        Seq<Item> overSources = cachedAllEnabled.copy().sort(it -> deficit.get(it, 0));
        for (Item src : overSources) {
            Seq<Unit> m = miners.get(src);
            int over = -deficit.get(src, 0);
            if (over <= tolerance) continue;

            // Пустые (без груза) и менее эффективные на текущей руде снимаем первыми
            m.sort((a, b) -> {
                int c = Boolean.compare(b.stack.amount == 0, a.stack.amount == 0);
                if (c != 0) return c;
                c = Float.compare(travelEfficiency(a.type, unitCore(a), src, oreCache),
                        travelEfficiency(b.type, unitCore(b), src, oreCache));
                return c != 0 ? c : Long.compare(assignedAt.get(a.id, 0L), assignedAt.get(b.id, 0L));
            });

            for (Unit u : m) {
                if (over <= 0 || budget <= 0) break;
                if (reassigned.contains(u.id)) continue;
                if (now - assignedAt.get(u.id, 0L) < minAssignmentMs) continue;

                Seq<Item> sticky = unitSticky.get(u);
                Seq<Item> cand = sticky.select(it -> it != src && deficit.get(it, 0) > 0 && isSafeFor(u, it)
                        && (!crowdControl || hasRoom(u, it, roomLeft, oreCache)));
                Item dst = pickBestTarget(u.type, unitCore(u), cand, deficit, oreCache);
                if (dst == null) continue;

                if (crowdControl) occupy(u, dst, roomLeft, oreCache);
                deficit.put(dst, deficit.get(dst, 0) - 1);
                deficit.put(src, deficit.get(src, 0) + 1);
                over--;
                budget--;
                reassigned.add(u.id);
                addToBatch(toBatchSend, dst, u);
            }
        }

        // --- C) Плавный обмен: медленные (Quasar/Pulsar) <-> быстрые (Mega/Poly) ---
        performSmoothSwaps(miners, unitSticky, reassigned, toBatchSend, oreCache, now, minAssignmentMs, budget);

        // --- D) Отправка команд ---
        for (var entry : toBatchSend.entries()) {
            sendMineItem(entry.value.toArray(), entry.key);
        }

        if (toFree.size > 0) {
            switch (freedMode) {
                case mine -> sendMineAuto(toFree.toArray());
                case assist -> sendAssist(toFree.toArray(), false);
                case park -> sendPark(toFree.toArray());
            }
        }
    }

    /**
     * Меняет местами медленного юнита на дальней руде и быстрого на ближней, если это
     * заметно увеличивает суммарную добычу (шт/сек) и оба отработали minAssignmentTime.
     */
    private static void performSmoothSwaps(
            ObjectMap<Item, Seq<Unit>> miners,
            ObjectMap<Unit, Seq<Item>> unitSticky,
            IntSet reassigned,
            ObjectMap<Item, IntSeq> toBatchSend,
            ObjectMap<Building, ObjectMap<Item, Tile>> oreCache,
            long now,
            long minAssignmentMs,
            int budget) {
        if (budget <= 0) return;

        Seq<Unit> slowPool = new Seq<>();
        Seq<Unit> fastPool = new Seq<>();
        ObjectMap<Unit, Item> currentOre = new ObjectMap<>();

        for (var entry : miners.entries()) {
            Item item = entry.key;
            for (Unit u : entry.value) {
                if (reassigned.contains(u.id)) continue;
                if (now - assignedAt.get(u.id, 0L) < minAssignmentMs) continue;
                currentOre.put(u, item);
                if (!u.type.flying) slowPool.add(u);      // quasar, pulsar
                else if (u.type != UnitTypes.mono) fastPool.add(u); // mega, poly
            }
        }
        if (slowPool.isEmpty() || fastPool.isEmpty()) return;

        // Пустых (без груза) меняем в первую очередь, чтобы не тащили лишний рейс к ядру
        slowPool.sort((a, b) -> Boolean.compare(b.stack.amount == 0, a.stack.amount == 0));
        fastPool.sort((a, b) -> Boolean.compare(b.stack.amount == 0, a.stack.amount == 0));

        int swapsLeft = budget;
        for (Unit slow : slowPool) {
            if (swapsLeft <= 0) break;
            if (reassigned.contains(slow.id)) continue;
            Item farItem = currentOre.get(slow);
            Building slowCore = unitCore(slow);
            if (farItem == null || slowCore == null) continue;

            Unit bestFast = null;
            Item bestCloseItem = null;
            float bestGain = MIN_SWAP_GAIN;

            for (Unit fast : fastPool) {
                if (reassigned.contains(fast.id)) continue;
                Item closeItem = currentOre.get(fast);
                if (closeItem == null || closeItem == farItem) continue;

                // Оба должны иметь право копать руду партнёра (учитывая кризис и безопасность)
                if (!unitSticky.get(slow).contains(closeItem) || !unitSticky.get(fast).contains(farItem)) continue;
                if (!isSafeFor(slow, closeItem) || !isSafeFor(fast, farItem)) continue;

                Building fastCore = unitCore(fast);
                if (fastCore == null) continue;

                float before = throughput(slow.type, slowCore, farItem, oreCache)
                        + throughput(fast.type, fastCore, closeItem, oreCache);
                float after = throughput(slow.type, slowCore, closeItem, oreCache)
                        + throughput(fast.type, fastCore, farItem, oreCache);
                float gain = after - before;

                if (gain > bestGain) {
                    bestGain = gain;
                    bestFast = fast;
                    bestCloseItem = closeItem;
                }
            }

            if (bestFast != null) {
                reassigned.add(slow.id);
                reassigned.add(bestFast.id);
                addToBatch(toBatchSend, bestCloseItem, slow);
                addToBatch(toBatchSend, farItem, bestFast);
                swapsLeft--;
            }
        }
    }

    /** Доступные юниту руды с учётом текущего режима (кризис / обычный) и сытости. */
    private static Seq<Item> validItemsFor(Unit u) {
        if (cachedIsGlobalCrisis) {
            Seq<Item> crisis = new Seq<>();
            for (Item it : cachedGlobalCrisisItems) {
                if (canTypeMine(u.type, it)) crisis.add(it);
            }
            if (!crisis.isEmpty()) return crisis;

            // Тип не достаёт до кризисной руды (например, poly при критическом титане)
            Seq<Item> hungry = new Seq<>();
            for (Item it : cachedAllEnabled) {
                if (!cachedSaturatedItems.contains(it) && canTypeMine(u.type, it)
                        && cachedItemAmounts.get(it, 0f) < cachedCrisisLimit) {
                    hungry.add(it);
                }
            }
            if (!hungry.isEmpty()) return hungry;
        }

        Seq<Item> normal = new Seq<>();
        for (Item it : cachedAllEnabled) {
            if (!cachedSaturatedItems.contains(it) && canTypeMine(u.type, it)) normal.add(it);
        }
        if (normal.isEmpty() && freedMode == FreedMode.mine) {
            for (Item it : cachedAllEnabled) {
                if (canTypeMine(u.type, it)) normal.add(it);
            }
        }
        return normal;
    }

    private static Item pickBestTarget(
            UnitType type,
            Building core,
            Seq<Item> candidates,
            ObjectMap<Item, Integer> deficit,
            ObjectMap<Building, ObjectMap<Item, Tile>> oreCache) {
        Item best = null;
        float bestScore = -1f;
        for (Item it : candidates) {
            int def = deficit.get(it, 0);
            if (def <= 0) continue;
            float eff = travelEfficiency(type, core, it, oreCache);
            float score = eff * (1f + Math.min(def, 4) * 0.15f);
            if (score > bestScore) {
                bestScore = score;
                best = it;
            }
        }
        return best;
    }

    private static Item pickFallbackTarget(
            UnitType type,
            Building core,
            Seq<Item> candidates,
            ObjectMap<Building, ObjectMap<Item, Tile>> oreCache) {
        Item best = null;
        float bestScore = -1f;
        for (Item it : candidates) {
            float w = cachedItemWeights.get(it, fullCoreWeight);
            float score = w * (0.5f + 0.5f * travelEfficiency(type, core, it, oreCache));
            if (score > bestScore) {
                bestScore = score;
                best = it;
            }
        }
        return best;
    }

    // ================== СКОРОСТЬ И ЭФФЕКТИВНОСТЬ ПО РАССТОЯНИЮ ==================

    /** Порядок раздачи: узкие и медленные вперёд, быстрые летуны на дальние руды. */
    private static int assignOrder(UnitType t) {
        if (t == UnitTypes.mono) return 0;
        if (t == UnitTypes.quasar) return 1;
        if (t == UnitTypes.pulsar) return 2;
        if (t == UnitTypes.poly) return 3;
        if (t == UnitTypes.mega) return 4;
        return 10 + t.id;
    }

    /** Какая доля времени рейса уходит на саму копку, а не на полёт (0..1). */
    private static float travelEfficiency(UnitType type, Building core, Item item, ObjectMap<Building, ObjectMap<Item, Tile>> oreCache) {
        if (core == null) return 1f;
        Tile ore = predictOre(core, item, oreCache);
        if (ore == null) return 0f;

        float mineRate = 60f * type.mineSpeed / (50f + 15f * item.hardness);
        if (mineRate <= 0f) return 0f;
        float mineTime = type.itemCapacity / mineRate;

        float moveSpeed = (type.flying ? type.speed : (type.canBoost ? type.speed * type.boostMultiplier : type.speed)) * 60f;
        if (moveSpeed <= 1f) moveSpeed = 1f;

        float flightDist = Math.max(0f, core.dst(ore.worldx(), ore.worldy()) - DIRECT_DEPOSIT_RADIUS);
        float flightTime = (2f * flightDist) / moveSpeed;

        return mineTime / (mineTime + flightTime);
    }

    /** Реальная производительность пары (тип юнита, ядро, руда) в предметах в секунду. */
    private static float throughput(UnitType type, Building core, Item item, ObjectMap<Building, ObjectMap<Item, Tile>> oreCache) {
        if (core == null) return 0f;
        Tile ore = predictOre(core, item, oreCache);
        if (ore == null) return 0f;

        float mineRate = 60f * type.mineSpeed / (50f + 15f * item.hardness);
        if (mineRate <= 0f) return 0f;
        float mineTime = type.itemCapacity / mineRate;

        float moveSpeed = (type.flying ? type.speed : (type.canBoost ? type.speed * type.boostMultiplier : type.speed)) * 60f;
        if (moveSpeed <= 1f) moveSpeed = 1f;

        float flightDist = Math.max(0f, core.dst(ore.worldx(), ore.worldy()) - DIRECT_DEPOSIT_RADIUS);
        float flightTime = (2f * flightDist) / moveSpeed;

        return type.itemCapacity / (mineTime + flightTime);
    }

    // ================== ОТПРАВКА КОМАНД ==================

    private static void stampSent(int[] ids, UnitCommand command) {
        for (int id : ids) lastAiCommand.put(id, command);
    }

    private static void sendRetreat(int[] ids, Vec2 target) {
        UnitCommandQueue.enqueue(
                new UnitCommandQueue.Order()
                        .command(UnitCommand.moveCommand)
                        .stance(UnitStance.boost)
                        .move(target)
                        .priority(UnitCommandQueue.PANIC)
                        .onSent(() -> stampSent(ids, UnitCommand.moveCommand)),
                ids);
    }

    private static void sendAssist(int[] ids, boolean boost) {
        UnitCommandQueue.Order order = new UnitCommandQueue.Order().command(UnitCommand.assistCommand);
        if (boost) order.stance(UnitStance.boost);
        UnitCommandQueue.enqueue(order.onSent(() -> stampSent(ids, UnitCommand.assistCommand)), ids);
    }

    private static void sendRepair(int[] ids) {
        UnitCommandQueue.enqueue(
                new UnitCommandQueue.Order()
                        .command(UnitCommand.repairCommand)
                        .onSent(() -> stampSent(ids, UnitCommand.repairCommand)),
                ids);
    }

    private static void sendMineAuto(int[] ids) {
        UnitCommandQueue.enqueue(
                new UnitCommandQueue.Order()
                        .command(UnitCommand.mineCommand)
                        .stance(UnitStance.mineAuto)
                        .onSent(() -> stampSent(ids, UnitCommand.mineCommand)),
                ids);
    }

    private static void sendMineItem(int[] ids, Item item) {
        UnitCommandQueue.enqueue(
                new UnitCommandQueue.Order()
                        .command(UnitCommand.mineCommand)
                        .item(item)
                        .onSent(() -> {
                            long sentAt = Time.millis();
                            for (int id : ids) {
                                lastAiCommand.put(id, UnitCommand.mineCommand);
                                assignedAt.put(id, sentAt);
                                notMiningSince.remove(id);
                            }
                        }),
                ids);
    }

    private static void sendPark(int[] ids) {
        ObjectMap<Building, IntSeq> byCore = new ObjectMap<>();
        for (int id : ids) {
            Unit u = Groups.unit.getByID(id);
            if (u == null) continue;
            Building c = unitCore(u);
            if (c == null) continue;
            IntSeq batch = byCore.get(c);
            if (batch == null) {
                batch = new IntSeq();
                byCore.put(c, batch);
            }
            batch.add(id);
        }
        for (var entry : byCore.entries()) {
            int[] batch = entry.value.toArray();
            UnitCommandQueue.enqueue(
                    new UnitCommandQueue.Order()
                            .command(UnitCommand.moveCommand)
                            .move(new Vec2(entry.key.x, entry.key.y))
                            .onSent(() -> stampSent(batch, UnitCommand.moveCommand)),
                    batch);
        }
    }

    // ================== GL: РЕМОНТ ПОВРЕЖДЁННЫХ ЮНИТОВ ==================

    /**
     * Miners below {@link #unitRepairGoHp} fly to the nearest repair point / repair tower of the team,
     * stay there until almost fully healed, then go back to the ore they were mining.
     */
    private static void handleUnitRepair() {
        if (player.team().core() == null) return;

        repairPads.clear();
        Seq<Building> flagged = Vars.indexer.getFlagged(player.team(), BlockFlag.repair);
        if (flagged != null) repairPads.addAll(flagged.select(b -> b.block instanceof RepairTurret || b.block instanceof RepairTower));
        for (Building b : player.team().data().buildings) {
            if (b.block instanceof RepairTower && !repairPads.contains(b)) repairPads.add(b);
        }
        if (repairPads.isEmpty()) {
            if (healingUnits.notEmpty()) releaseHealing(null);
            return;
        }

        ObjectMap<Building, IntSeq> moves = new ObjectMap<>();
        IntSeq healed = new IntSeq();

        for (Unit u : Groups.unit) {
            if (u.team != player.team() || !u.isCommandable() || !isManagedMinerType(u.type)) continue;
            if (manualUnits.contains(u.id)) continue;

            float hp = u.maxHealth <= 0f ? 1f : u.health / u.maxHealth;
            Building pad = nearestPad(u);

            if (healingUnits.contains(u.id)) {
                if (pad == null || hp >= unitRepairDoneHp) {
                    healed.add(u.id);
                } else if (u.dst(pad) > repairRadius(pad) * 0.75f && !isCommand(u, UnitCommand.moveCommand)) {
                    moves.get(pad, IntSeq::new).add(u.id);
                }
                continue;
            }

            if (pad != null && hp < unitRepairGoHp) {
                healingUnits.add(u.id);
                assistingUnits.remove(u.id);
                retreating.remove(u.id);
                Item mined = currentMinedItem(u);
                if (mined != null) healingItem.put(u.id, mined);
                moves.get(pad, IntSeq::new).add(u.id);
            }
        }

        for (var e : moves.entries()) {
            int[] ids = e.value.toArray();
            // mechs (pulsar/quasar) fly to the pad instead of walking
            UnitCommandQueue.enqueue(
                    new UnitCommandQueue.Order()
                            .command(UnitCommand.moveCommand)
                            .stance(UnitStance.boost)
                            .move(new Vec2(e.key.x, e.key.y))
                            .onSent(() -> stampSent(ids, UnitCommand.moveCommand)),
                    ids);
        }
        if (healed.size > 0) releaseHealing(healed);
    }

    /** Sends healed units (or all healing units, if ids is null) back to mining. */
    private static void releaseHealing(IntSeq ids) {
        if (ids == null) {
            IntSeq all = new IntSeq();
            healingUnits.each(all::add);
            ids = all;
        }
        ObjectMap<Item, IntSeq> byItem = new ObjectMap<>();
        IntSeq plain = new IntSeq();
        for (int i = 0; i < ids.size; i++) {
            int id = ids.get(i);
            healingUnits.remove(id);
            Item item = healingItem.remove(id);
            if (Groups.unit.getByID(id) == null) continue;
            if (item != null) byItem.get(item, IntSeq::new).add(id);
            else plain.add(id);
        }
        for (var e : byItem.entries()) sendMineItem(e.value.toArray(), e.key);
        if (plain.size > 0) sendMineAuto(plain.toArray());
    }

    /** Nearest repair pad that is not under fire, preferring powered ones. */
    private static Building nearestPad(Unit u) {
        Building best = null, bestAny = null;
        float bestD = Float.MAX_VALUE, bestAnyD = Float.MAX_VALUE;
        for (Building b : repairPads) {
            if (!b.isValid()) continue;
            if (oreSafetyEnabled && OreSafety.isThreatened(b.x, b.y)) continue;
            float d = u.dst2(b);
            if (d < bestAnyD) { bestAnyD = d; bestAny = b; }
            if (b.efficiency > 0.01f && d < bestD) { bestD = d; best = b; }
        }
        return best != null ? best : bestAny;
    }

    private static float repairRadius(Building b) {
        if (b.block instanceof RepairTurret rt) return Math.max(24f, rt.repairRadius);
        if (b.block instanceof RepairTower rt) return Math.max(24f, rt.range);
        return 48f;
    }

    // ================== ВСПОМОГАТЕЛЬНЫЕ МЕТОДЫ ==================

    private static boolean isManagedMinerType(UnitType type) {
        if (type == UnitTypes.mono) return mineMonos;
        if (type == UnitTypes.poly) return minePolys;
        if (type == UnitTypes.mega) return mineMegas;
        if (type == UnitTypes.pulsar) return minePulss;
        if (type == UnitTypes.quasar) return mineQuazs;
        return false;
    }

    private static boolean canTypeMine(UnitType type, Item item) {
        return type.mineTier >= item.hardness && canMine(type, item);
    }

    private static boolean canMineAny(UnitType type, Seq<Item> items) {
        for (Item it : items) {
            if (canTypeMine(type, it)) return true;
        }
        return false;
    }

    private static boolean anyCanMine(Seq<Unit> pool, Item item) {
        for (Unit u : pool) {
            if (canTypeMine(u.type, item)) return true;
        }
        return false;
    }

    private static Building unitCore(Unit u) {
        Building c = u.closestCore();
        return c != null ? c : player.team().core();
    }

    private static Tile predictOre(Building core, Item item, ObjectMap<Building, ObjectMap<Item, Tile>> cache) {
        if (core == null) return null;
        ObjectMap<Item, Tile> byItem = cache.get(core);
        if (byItem == null) {
            byItem = new ObjectMap<>();
            cache.put(core, byItem);
        }
        if (byItem.containsKey(item)) return byItem.get(item);
        Tile ore = Vars.indexer.findClosestOre(core.x, core.y, item);
        byItem.put(item, ore);
        return ore;
    }

    private static boolean hasRoom(Unit u, Item item, IntMap<Integer> room, ObjectMap<Building, ObjectMap<Item, Tile>> cache) {
        Tile ore = predictOre(unitCore(u), item, cache);
        if (ore == null) return true;
        return room.get(ore.pos(), Math.max(crowdSlack, 8)) > 0;
    }

    private static void occupy(Unit u, Item item, IntMap<Integer> room, ObjectMap<Building, ObjectMap<Item, Tile>> cache) {
        Tile ore = predictOre(unitCore(u), item, cache);
        if (ore == null) return;
        int pack = ore.pos();
        room.put(pack, Math.max(0, room.get(pack, Math.max(crowdSlack, 8)) - 1));
    }

    private static boolean isSafeFor(Unit u, Item item) {
        return !oreSafetyEnabled || OreSafety.isItemSafeForUnit(u, item);
    }

    private static void addToBatch(ObjectMap<Item, IntSeq> batches, Item item, Unit u) {
        IntSeq seq = batches.get(item);
        if (seq == null) {
            seq = new IntSeq();
            batches.put(item, seq);
        }
        seq.add(u.id);
    }

    private static Item currentMinedItem(Unit u) {
        if (!(u.controller() instanceof CommandAI cai) || cai.command != UnitCommand.mineCommand) return null;
        for (Item it : MINE_ITEMS) {
            if (cai.hasStance(ItemUnitStance.getByItem(it))) return it;
        }
        return null;
    }

    private static boolean isPlayerBuilding() {
        Unit u = player.unit();
        if (u == null) return false;
        float maxDist = (AIHelpRad * 8f) * 2f;

        if (u.activelyBuilding()) {
            var plan = u.buildPlan();
            if (plan != null && u.dst(plan.drawx(), plan.drawy()) <= maxDist) return true;
        }
        if (u.plans.size > 0) {
            for (var plan : u.plans) {
                if (u.dst(plan.drawx(), plan.drawy()) <= maxDist) return true;
            }
        }
        return false;
    }

    // ================== СНИМОК "КТО ЧТО КОПАЕТ" ДЛЯ HUD ==================

    public static class MiningRow {
        public UnitType type;
        public int total;
        public int noOre;
        public final ObjectMap<Item, Integer> byItem = new ObjectMap<>();

        public int mined(Item item) {
            return byItem.get(item, 0);
        }
    }

    public static void miningSnapshot(Seq<MiningRow> out) {
        out.clear();
        if (player == null || Vars.state == null || Vars.state.isMenu()) return;

        ObjectMap<UnitType, MiningRow> rows = new ObjectMap<>();
        Seq<ItemUnitStance> stances = ItemUnitStance.all();

        for (Unit u : Groups.unit) {
            if (u.team != player.team() || !u.isCommandable() || u.type.mineTier <= 0) continue;

            MiningRow row = rows.get(u.type);
            if (row == null) {
                row = new MiningRow();
                row.type = u.type;
                rows.put(u.type, row);
            }
            row.total++;

            Item mined = null;
            if (u.controller() instanceof CommandAI cai && cai.command == UnitCommand.mineCommand) {
                for (int i = 0; i < stances.size; i++) {
                    ItemUnitStance s = stances.get(i);
                    if (cai.hasStance(s)) {
                        mined = s.item;
                        break;
                    }
                }
            }

            if (mined == null) row.noOre++;
            else row.byItem.put(mined, row.byItem.get(mined, 0) + 1);
        }

        for (MiningRow row : rows.values()) out.add(row);
        out.sort((a, b) -> Integer.compare(hudOrder(a.type), hudOrder(b.type)));
    }

    private static int hudOrder(UnitType t) {
        if (t == UnitTypes.mono) return 0;
        if (t == UnitTypes.poly) return 1;
        if (t == UnitTypes.pulsar) return 2;
        if (t == UnitTypes.mega) return 3;
        if (t == UnitTypes.quasar) return 4;
        return 100 + t.id;
    }
}