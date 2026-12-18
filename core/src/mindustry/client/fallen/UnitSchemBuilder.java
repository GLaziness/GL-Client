package mindustry.client.fallen;

import arc.*;
import arc.func.*;
import arc.graphics.*;
import arc.graphics.g2d.*;
import arc.math.*;
import arc.math.geom.*;
import arc.scene.ui.*;
import arc.scene.ui.layout.*;
import arc.struct.*;
import arc.util.*;
import mindustry.ai.types.*;
import mindustry.client.*;
import mindustry.client.antigrief.*;
import mindustry.content.*;
import mindustry.ctype.*;
import mindustry.entities.units.*;
import mindustry.game.EventType.*;
import mindustry.game.*;
import mindustry.gen.*;
import mindustry.graphics.*;
import mindustry.type.*;
import mindustry.ui.*;
import mindustry.ui.dialogs.*;
import mindustry.world.*;
import mindustry.world.blocks.ConstructBlock.*;
import mindustry.world.blocks.logic.*;
import mindustry.world.blocks.logic.LogicBlock.*;

import static mindustry.Vars.*;

/**
 * Стройка схем и планов игрока юнитами через микропроцессор: берём свободных юнитов-строителей
 * (по умолчанию поли и мег, настраивается в диалоге по ПКМ), ставим рядом с игроком микропроцессор,
 * код которого биндит юнита и строит блоки через ucontrol build.
 * При мульти-стройке юниты распределяются по фактическому времени стройки: тяжёлые блоки (например Т5 завод)
 * строятся кооперативно несколькими юнитами, мелкие балансируются с учётом скорости стройки,
 * а освободившиеся раньше времени юниты перенаправляются помогать оставшимся.
 * В автоматическом режиме ({@link #autoMode}) перехватывает все планы стройки игрока в общую очередь
 * с переиспользованием активных процессоров и соблюдением лимита юнитов.
 */
public class UnitSchemBuilder{
    /** Блоков в одной заливке кода: 4 инструкции на блок плюс заголовок и хвост в пределах 1000. */
    private static final int chunkSize = 240;
    /** Сколько ждём прогресса по блоку, когда юнит уже рядом, прежде чем пропустить его. */
    private static final float stuckTime = 30f * 60f;
    /** Сколько ждём, пока юнит сломает процессор. */
    private static final float cleanupTime = 20f * 60f;
    /** Сколько ждём, пока процессор найдёт себе юнита, прежде чем перезапустить код. */
    private static final float unitWaitTime = 10f * 60f;
    private static final float approachRadius = 8f;
    /** Дефолтный максимум юнитов одновременно. */
    static final int defaultMaxUnits = 8;
    /** Абсолютный верхний предел ползунка лимита юнитов. */
    static final int maxUnitsCap = 16;
    /** Минимальные накладные расходы процессора на один блок (4 инструкции при 2 ipt + подтверждение getBlock), сек. */
    static final float blockOverheadSec = 0.08f;
    /** Минимальный выигрыш по времени (сек), ради которого имеет смысл добавлять ещё один процессор/юнит. */
    static final float minSavingSec = 1.0f;
    /** Минимальное время стройки блока самым быстрым юнитом (сек), чтобы строить его кооперативно. */
    static final float minCoopBlockSec = 2.0f;
    /** Минимальное оставшееся время работы у другой задачи (сек), чтобы освободившийся юнит полетел помогать. */
    static final float minAssistSec = 3.0f;
    /** Порог оставшегося времени тяжёлого блока (сек) для кооперативной помощи на лету. */
    static final float minCoopAssistSec = 2.5f;

    private static final String keyAutoMode = "unitbuildauto";
    private static final String keyAutoBreak = "unitbuildautobreak";
    private static final String keyMulti = "unitbuildmulti";
    private static final String keyTargetSec = "unitbuildtimeperunit";
    private static final String keyMaxUnits = "unitbuildmaxunits";
    private static final String keyPreview = "unitbuildpreview";
    private static final String keyTypePrefix = "unitbuild.type.";

    /** Выбран пункт меню экспорта схемы - следующая вставка схемы уйдёт юниту, а не игроку. */
    public static boolean armed;
    /** Автоматический режим: все планы стройки игрока перехватываются в очередь юнитов. */
    public static boolean autoMode = Core.settings != null && Core.settings.getBool(keyAutoMode, false);
    /** Перехватывать ли также планы сноса блоков в автоматическом режиме. */
    public static boolean autoBreak = Core.settings != null && Core.settings.getBool(keyAutoBreak, false);

    private static final Seq<Job> jobs = new Seq<>();
    private static final Seq<BuildGroup> groups = new Seq<>();
    private static final Seq<BuildPlan> autoPending = new Seq<>();
    private static @Nullable BuildGroup autoGroup;
    private static final Interval timer = new Interval();
    private static float lastFallbackHint;

    static{
        Events.on(WorldLoadEvent.class, e -> {
            jobs.clear();
            groups.clear();
            autoPending.clear();
            autoGroup = null;
            armed = false;
            lastFallbackHint = 0f;
        });
        Events.run(Trigger.update, () -> {
            if(armed && control.input.selectPlans.isEmpty()) armed = false;
            if(!state.isGame() || !timer.get(30f)) return;
            processAutoQueue();
            for(int i = jobs.size - 1; i >= 0; i--){
                if(jobs.get(i).update()) jobs.remove(i);
            }
            pruneGroups();
        });
        Events.run(Trigger.draw, UnitSchemBuilder::drawPlans);
    }

    /** Переключает режим автоматической отправки всех планов стройки игрока юнитам. */
    public static void toggleAutoMode(){
        autoMode = !autoMode;
        Core.settings.put(keyAutoMode, autoMode);
        if(autoMode && state.isGame() && (!state.rules.logicUnitControl || !state.rules.logicUnitBuild)){
            ui.showInfoFade(arc.Core.bundle.get("gl.fd.usb.banned"));
        }else{
            ui.showInfoFade(arc.Core.bundle.get("gl.fd.usb.auto") + ": " + arc.Core.bundle.get(autoMode ? "on" : "off"));
        }
    }

    /** Есть ли сейчас активные задачи или планы в очереди. */
    public static boolean hasActiveWork(){
        return !jobs.isEmpty() || !autoPending.isEmpty();
    }

    /** Максимум одновременно задействованных юнитов-строителей из настроек. */
    public static int maxUnits(){
        return Mathf.clamp(Core.settings.getInt(keyMaxUnits, defaultMaxUnits), 1, maxUnitsCap);
    }

    /** Целевое время стройки (сек) из настроек. */
    public static float targetBuildSec(){
        return Mathf.clamp(Core.settings.getInt(keyTargetSec, 10), 5, 60);
    }

    /** Включён ли режим нескольких юнитов. */
    public static boolean multiEnabled(){
        return Core.settings.getBool(keyMulti, false);
    }

    /** Показывать ли неинтерактивное превью планов юнитов. */
    public static boolean previewEnabled(){
        return Core.settings.getBool(keyPreview, true);
    }

    /** Может ли данный тип юнита в принципе использоваться как логический строитель. */
    public static boolean isBuilderUnitType(@Nullable UnitType type){
        if(type == null) return false;
        if(type.buildSpeed <= 0f || !type.logicControllable || type.internal || type.hidden || type.coreUnitDock) return false;
        return type != UnitTypes.alpha && type != UnitTypes.beta && type != UnitTypes.gamma;
    }

    /** Все доступные типы юнитов-строителей (летающие сверху, внутри - по убыванию buildSpeed). */
    public static Seq<UnitType> allBuilderTypes(){
        Seq<UnitType> list = new Seq<>();
        for(UnitType u : content.units()){
            if(isBuilderUnitType(u)) list.add(u);
        }
        list.sort((a, b) -> {
            int fly = Boolean.compare(b.flying, a.flying);
            if(fly != 0) return fly;
            int boost = Boolean.compare(b.canBoost, a.canBoost);
            if(boost != 0) return boost;
            int spd = Float.compare(b.buildSpeed, a.buildSpeed);
            return spd != 0 ? spd : a.name.compareTo(b.name);
        });
        return list;
    }

    /** Включён ли конкретный тип юнита-строителя (по умолчанию - только поли и мега). */
    public static boolean isUnitTypeEnabled(@Nullable UnitType type){
        if(!isBuilderUnitType(type)) return false;
        boolean def = type == UnitTypes.poly || type == UnitTypes.mega;
        return Core.settings.getBool(keyTypePrefix + type.name, def);
    }

    public static void setUnitTypeEnabled(UnitType type, boolean enabled){
        Core.settings.put(keyTypePrefix + type.name, enabled);
    }

    /** Проверяет, нужно ли перехватывать планы стройки игрока в автоматическом режиме. */
    public static boolean shouldInterceptPlans(){
        if(!autoMode || !state.isGame()) return false;
        if(!state.rules.logicUnitControl || !state.rules.logicUnitBuild) return false;
        return player.unit() != null && player.unit().canBuild();
    }

    /** Проверяет, нужно ли перехватывать планы сноса блоков в автоматическом режиме. */
    public static boolean shouldInterceptBreaks(){
        if(!autoMode || !autoBreak || !state.isGame()) return false;
        if(!state.rules.logicUnitControl || !state.rules.logicUnitDeconstruct) return false;
        return player.unit() != null && player.unit().canBuild();
    }

    /** Есть ли активный процессор стройки юнитами на данном тайле. */
    public static boolean isActiveProcessorAt(int x, int y){
        for(Job j : jobs){
            if(j.procX == x && j.procY == y) return true;
        }
        return false;
    }

    /** Есть ли активный (незавершённый) план сноса юнитами на данном тайле. */
    public static boolean hasBreakPlanAt(int x, int y){
        for(BuildGroup g : groups){
            for(BuildPlan p : g.allPlans){
                if(p.breaking && p.x == x && p.y == y && !g.done.contains(p) && !g.skipped.contains(p)) return true;
            }
        }
        return false;
    }

    /**
     * Добавляет партию планов игрока (стройки и/или сноса) в автоматическую очередь юнитов.
     * @return true, если планы приняты в очередь юнитов; false - если юнитов нет и строить должен сам игрок.
     */
    public static boolean enqueueAuto(Seq<BuildPlan> batch){
        if(!autoMode || !state.isGame() || batch.isEmpty()) return false;
        if(!state.rules.logicUnitControl || player.unit() == null || !player.unit().canBuild()) return false;
        Team team = player.team();

        Seq<BuildPlan> filtered = new Seq<>();
        for(BuildPlan plan : batch){
            if(plan.breaking){
                if(!autoBreak || !state.rules.logicUnitDeconstruct) continue;
                Tile tile = world.tile(plan.x, plan.y);
                if(tile == null) continue;
                if(tile.build != null) tile = tile.build.tile;
                if(isActiveProcessorAt(tile.x, tile.y)) continue;
                if(!Build.validBreak(team, tile.x, tile.y)) continue;
                BuildPlan bp = new BuildPlan(tile.x, tile.y);
                filtered.add(bp);
            }else{
                if(!state.rules.logicUnitBuild) continue;
                Block block = plan.block;
                if(block == null || !block.canBeBuilt() || !block.unlockedNow()) continue;
                if(isDone(plan)) continue;
                if(overlapsActiveProcessor(plan)) continue;
                if(!Build.validPlaceIgnoreUnits(block, team, plan.x, plan.y, plan.rotation, true, false)) continue;
                filtered.add(plan.copy());
            }
        }
        if(filtered.isEmpty()) return false;

        boolean hasActiveAuto = autoGroup != null && autoGroup.hasActiveJobs();
        if(!hasActiveAuto){
            //если нет ни активных авто-процессоров, ни свободных включённых юнитов - не блокируем игрока
            if(jobs.size < maxUnits()){
                Seq<Unit> free = findFreeUnits(filtered.first().drawx(), filtered.first().drawy());
                if(free.isEmpty()){
                    if(Time.time - lastFallbackHint > 5f * 60f){
                        lastFallbackHint = Time.time;
                        ui.showInfoFade(arc.Core.bundle.get("gl.fd.usb.nofreeplayer"));
                    }
                    return false;
                }
            }else if(jobs.isEmpty()){
                return false;
            }
        }

        if(autoGroup == null){
            autoGroup = new BuildGroup(new Seq<>(), true);
            groups.add(autoGroup);
        }

        for(BuildPlan plan : filtered){
            addOrReplaceAutoPlan(autoGroup, plan);
        }
        return true;
    }

    private static boolean overlapsActiveProcessor(BuildPlan plan){
        if(plan.block == null) return isActiveProcessorAt(plan.x, plan.y);
        Rect bounds = plan.bounds(Tmp.r1);
        for(Job j : jobs){
            if(bounds.contains(j.procX * tilesize, j.procY * tilesize)) return true;
        }
        return false;
    }

    /** Добавляет план в autoGroup/autoPending, обновляя дубликат или заменяя перекрывающийся незавершённый план. */
    private static void addOrReplaceAutoPlan(BuildGroup group, BuildPlan incoming){
        if(incoming.breaking){
            for(int i = group.allPlans.size - 1; i >= 0; i--){
                BuildPlan old = group.allPlans.get(i);
                if(group.done.contains(old) || group.skipped.contains(old)) continue;
                if(old.breaking && old.x == incoming.x && old.y == incoming.y) return;
                if(!old.breaking && old.x == incoming.x && old.y == incoming.y){
                    Building b = world.build(old.x, old.y);
                    if(b instanceof ConstructBuild cb && cb.wasConstructing && cb.current == old.block) continue;
                    group.allPlans.remove(i);
                    autoPending.remove(old, true);
                    for(Job j : group.jobs){
                        if(j.remaining.remove(old, true) && j.current == old) j.current = null;
                    }
                }
            }
            group.allPlans.add(incoming);
            autoPending.add(incoming);
            return;
        }

        Rect inBounds = incoming.bounds(Tmp.r1);
        for(int i = group.allPlans.size - 1; i >= 0; i--){
            BuildPlan old = group.allPlans.get(i);
            if(group.done.contains(old) || group.skipped.contains(old)) continue;
            if(old.breaking) continue;
            if(old.x == incoming.x && old.y == incoming.y && old.block == incoming.block
                && (!incoming.block.rotate || old.rotation == incoming.rotation)){
                old.config = incoming.config;
                return;
            }
            if(old.bounds(Tmp.r2).overlaps(inBounds)){
                //если блок ещё не начали строить - заменяем старый план на новый
                Building b = world.build(old.x, old.y);
                if(b instanceof ConstructBuild cb && cb.current == old.block) continue;
                group.allPlans.remove(i);
                autoPending.remove(old, true);
                for(Job j : group.jobs){
                    if(j.remaining.remove(old, true) && j.current == old){
                        j.current = null;
                    }
                }
            }
        }
        group.allPlans.add(incoming);
        autoPending.add(incoming);
    }

    /** Разбирает накопленную очередь авто-планов: переиспользует активные процессоры и масштабирует до maxUnits(). */
    private static void processAutoQueue(){
        if(autoPending.isEmpty() || autoGroup == null) return;
        if(!state.rules.logicUnitControl || (!state.rules.logicUnitBuild && !state.rules.logicUnitDeconstruct)) return;
        if(player.unit() == null || !player.unit().canBuild()) return;

        for(int i = autoPending.size - 1; i >= 0; i--){
            BuildPlan plan = autoPending.get(i);
            if(isDone(plan)){
                autoPending.remove(i);
                autoGroup.markDone(plan);
            }
        }
        if(autoPending.isEmpty()) return;

        Seq<Job> activeAuto = new Seq<>();
        for(Job j : autoGroup.jobs){
            if(j.phase != Job.Phase.cleanup) activeAuto.add(j);
        }

        int freeSlots = Math.max(0, maxUnits() - jobs.size);
        float[] pendingWorks = new float[autoPending.size];
        float pendingTotalWork = 0f;
        for(int i = 0; i < autoPending.size; i++){
            pendingWorks[i] = remainingWork(autoPending.get(i));
            pendingTotalWork += pendingWorks[i];
        }

        //случай 1: активных авто-процессоров ещё нет - запускаем как новую партию с учётом свободных слотов
        if(activeAuto.isEmpty()){
            if(freeSlots <= 0) return; //ждём освобождения слота, превью уже видно
            Seq<Unit> freeUnits = findFreeUnits(autoPending.first().drawx(), autoPending.first().drawy());
            if(freeUnits.isEmpty()) return;

            int cap = Math.min(freeUnits.size, freeSlots);
            float[] availSpeeds = new float[cap];
            for(int i = 0; i < cap; i++) availSpeeds[i] = freeUnits.get(i).type.buildSpeed;

            int wanted = chooseUnitCount(pendingTotalWork, autoPending.size, availSpeeds, multiEnabled(), targetBuildSec(), cap);
            Seq<Point2> spots = findProcessorSpots(autoPending, wanted);
            if(spots.isEmpty()) return;

            int parts = spots.size;
            freeUnits.truncate(parts);
            float[] chosenSpeeds = new float[parts];
            for(int i = 0; i < parts; i++) chosenSpeeds[i] = freeUnits.get(i).type.buildSpeed;

            Seq<Seq<BuildPlan>> assigned = distributePlans(autoPending, pendingWorks, chosenSpeeds);
            int spawned = 0;
            for(int i = 0; i < parts; i++){
                Seq<BuildPlan> part = assigned.get(i);
                if(part.isEmpty()) continue;
                Point2 spot = spots.get(spawned++);
                Job job = new Job(autoGroup, part, freeUnits.get(i).type, spot.x, spot.y);
                autoGroup.jobs.add(job);
                jobs.add(job);
            }
            if(spawned > 0) autoPending.clear();
            return;
        }

        //случай 2: активные авто-процессоры уже работают - докидываем планы в них и при необходимости добавляем ещё юнитов
        float existingWork = 0f;
        int existingCount = 0;
        ObjectSet<BuildPlan> seenExisting = new ObjectSet<>();
        for(Job j : activeAuto){
            for(int i = 0; i < j.remaining.size; i++){
                BuildPlan p = j.remaining.get(i);
                if(isDone(p) || !seenExisting.add(p)) continue;
                existingWork += remainingWork(p);
                existingCount++;
            }
        }

        Seq<Unit> extraUnits = new Seq<>();
        Seq<Point2> extraSpots = new Seq<>();
        if(multiEnabled() && freeSlots > 0){
            Seq<Unit> freeUnits = findFreeUnits(autoPending.first().drawx(), autoPending.first().drawy());
            int canAdd = Math.min(freeUnits.size, freeSlots);
            if(canAdd > 0){
                int totalCap = activeAuto.size + canAdd;
                float[] combinedSpeeds = new float[totalCap];
                for(int i = 0; i < activeAuto.size; i++) combinedSpeeds[i] = activeAuto.get(i).type.buildSpeed;
                for(int i = 0; i < canAdd; i++) combinedSpeeds[activeAuto.size + i] = freeUnits.get(i).type.buildSpeed;

                float totalWork = existingWork + pendingTotalWork;
                int totalBlocks = existingCount + autoPending.size;
                float target = targetBuildSec();

                int chosen = activeAuto.size;
                float curTime = estimateMakespan(totalWork, totalBlocks, combinedSpeeds, chosen);
                while(chosen < totalCap && curTime > target){
                    float nextTime = estimateMakespan(totalWork, totalBlocks, combinedSpeeds, chosen + 1);
                    if(curTime - nextTime < minSavingSec) break;
                    chosen++;
                    curTime = nextTime;
                }
                int extraWanted = chosen - activeAuto.size;
                if(extraWanted > 0){
                    extraSpots = findProcessorSpots(autoPending, extraWanted);
                    for(int i = 0; i < extraSpots.size; i++) extraUnits.add(freeUnits.get(i));
                }
            }
        }

        int m = activeAuto.size + extraUnits.size;
        float[] workerSpeeds = new float[m];
        float[] workerLoads = new float[m];
        for(int i = 0; i < activeAuto.size; i++){
            Job j = activeAuto.get(i);
            workerSpeeds[i] = j.type.buildSpeed;
            workerLoads[i] = j.estimatedRemainingTime();
        }
        for(int i = 0; i < extraUnits.size; i++){
            workerSpeeds[activeAuto.size + i] = extraUnits.get(i).type.buildSpeed;
            workerLoads[activeAuto.size + i] = 0f;
        }

        Seq<Seq<BuildPlan>> additions = distributeIncremental(autoPending, pendingWorks, workerSpeeds, workerLoads);
        for(int i = 0; i < activeAuto.size; i++){
            Seq<BuildPlan> add = additions.get(i);
            if(add.isEmpty()) continue;
            Job j = activeAuto.get(i);
            boolean wasEmpty = j.remaining.isEmpty();
            for(int p = 0; p < add.size; p++){
                BuildPlan bp = add.get(p);
                if(!j.remaining.contains(bp, true)) j.remaining.add(bp);
            }
            if(j.phase == Job.Phase.building && (wasEmpty || !j.programmed.contains(j.remaining.first()))){
                j.setProgram(j.buildProgram());
            }
        }

        int usedExtraSpots = 0;
        for(int i = 0; i < extraUnits.size; i++){
            Seq<BuildPlan> part = additions.get(activeAuto.size + i);
            if(part.isEmpty()) continue;
            Point2 spot = extraSpots.get(usedExtraSpots++);
            Job job = new Job(autoGroup, part, extraUnits.get(i).type, spot.x, spot.y);
            autoGroup.jobs.add(job);
            jobs.add(job);
        }

        autoPending.clear();
    }

    private static void pruneGroups(){
        for(int i = groups.size - 1; i >= 0; i--){
            BuildGroup g = groups.get(i);
            if(g == autoGroup){
                if(g.jobs.isEmpty() && autoPending.isEmpty()){
                    groups.remove(i);
                    autoGroup = null;
                }
            }else if(g.jobs.isEmpty()){
                groups.remove(i);
            }
        }
    }

    /** Отменяет все текущие стройки и очищает очередь, переводя активные процессоры в снос. */
    public static void cancelAll(){
        autoPending.clear();
        for(int i = jobs.size - 1; i >= 0; i--){
            Job j = jobs.get(i);
            j.remaining.clear();
            if(j.phase == Job.Phase.placing){
                if(player.unit() != null){
                    player.unit().plans.remove(p -> p.x == j.procX && p.y == j.procY && !p.breaking);
                }
                j.group.jobs.remove(j, true);
                jobs.remove(i);
            }else if(j.phase == Job.Phase.building){
                j.phase = Job.Phase.cleanup;
                j.current = null;
                j.currentProgress = -1f;
                j.lastChange = Time.time;
                j.setProgram(j.buildProgram());
            }
        }
        for(BuildGroup g : groups){
            g.allPlans.clear();
        }
        pruneGroups();
        ui.showInfoFade(arc.Core.bundle.get("gl.fd.usb.cancelled"));
    }

    /** Пункт меню экспорта: схема в руку, клик по месту запускает стройку юнитом. */
    public static void arm(Schematic schem){
        if(!state.isGame()) return;
        if(!state.rules.logicUnitControl || !state.rules.logicUnitBuild){
            ui.showInfoFade(arc.Core.bundle.get("gl.fd.usb.banned"));
            return;
        }
        control.input.useSchematic(schem);
        armed = true;
        ui.showInfoFade(arc.Core.bundle.get("gl.fd.usb.pick"));
    }

    /** Вызывается вместо обычной вставки схемы, пока {@link #armed}. */
    public static void launch(Seq<BuildPlan> selected){
        armed = false;
        Team team = player.team();

        Seq<BuildPlan> plans = new Seq<>();
        for(BuildPlan plan : selected){
            Block block = plan.block;
            if(block == null || plan.breaking || !block.canBeBuilt() || !block.unlockedNow()) continue;
            if(isDone(plan)) continue;
            if(!Build.validPlace(block, team, plan.x, plan.y, plan.rotation)) continue;
            plans.add(plan.copy());
        }
        if(plans.isEmpty()){
            ui.showInfoFade(arc.Core.bundle.get("gl.fd.usb.nothing"));
            return;
        }

        if(player.unit() == null || !player.unit().canBuild()){
            ui.showInfoFade(arc.Core.bundle.get("gl.fd.usb.needbuilder"));
            return;
        }

        int limit = maxUnits();
        int freeSlots = Math.max(0, limit - jobs.size);
        if(freeSlots <= 0){
            ui.showInfoFade(arc.Core.bundle.format("gl.fd.usb.limit", limit));
            return;
        }

        Seq<Unit> units = findFreeUnits(plans.first().drawx(), plans.first().drawy());
        if(units.isEmpty()){
            ui.showInfoFade(arc.Core.bundle.get("gl.fd.usb.nofree"));
            return;
        }

        float[] planWorks = new float[plans.size];
        float totalWork = 0f;
        for(int i = 0; i < plans.size; i++){
            planWorks[i] = blockWork(plans.get(i).block);
            totalWork += planWorks[i];
        }

        int cap = Math.min(units.size, freeSlots);
        float[] availableSpeeds = new float[cap];
        for(int i = 0; i < cap; i++) availableSpeeds[i] = units.get(i).type.buildSpeed;

        int wanted = chooseUnitCount(totalWork, plans.size, availableSpeeds, multiEnabled(), targetBuildSec(), cap);

        //заранее ищем свободные тайлы под процессоры, чтобы при нехватке мест распределить всю схему между доступными
        Seq<Point2> spots = findProcessorSpots(plans, wanted);
        if(spots.isEmpty()){
            ui.showInfoFade(arc.Core.bundle.get("gl.fd.usb.noprocspot"));
            return;
        }

        int parts = spots.size;
        units.truncate(parts);
        float[] chosenSpeeds = new float[parts];
        for(int i = 0; i < parts; i++) chosenSpeeds[i] = units.get(i).type.buildSpeed;

        Seq<Seq<BuildPlan>> assigned = distributePlans(plans, planWorks, chosenSpeeds);
        int nonEmpty = 0;
        for(int i = 0; i < parts; i++){
            if(!assigned.get(i).isEmpty()) nonEmpty++;
        }

        BuildGroup group = new BuildGroup(plans, nonEmpty > 1);
        float[] usedSpeeds = new float[parts];
        ObjectIntMap<UnitType> typeCounts = new ObjectIntMap<>();
        int started = 0;
        for(int i = 0; i < parts; i++){
            Seq<BuildPlan> part = assigned.get(i);
            if(part.isEmpty()) continue;

            Point2 spot = spots.get(started);
            UnitType type = units.get(i).type;
            Job job = new Job(group, part, type, spot.x, spot.y);
            group.jobs.add(job);
            jobs.add(job);
            usedSpeeds[started] = type.buildSpeed;
            typeCounts.increment(type, 0, 1);
            started++;
        }

        if(started == 0){
            ui.showInfoFade(arc.Core.bundle.get("gl.fd.usb.noprocspot"));
            return;
        }
        groups.add(group);
        float estSec = estimateMakespan(totalWork, plans.size, usedSpeeds, started);
        StringBuilder msg = new StringBuilder();
        msg.append(arc.Core.bundle.format("gl.fd.usb.started", plans.size, started, Math.max(1, Math.round(estSec))));
        if(started > 1){
            msg.append(" (");
            boolean first = true;
            for(ObjectIntMap.Entry<UnitType> e : typeCounts.entries()){
                if(!first) msg.append(", ");
                first = false;
                msg.append(e.key.localizedName).append(' ').append(e.value);
            }
            msg.append(')');
        }
        if(spots.size < wanted) msg.append(", ").append(arc.Core.bundle.get("gl.fd.usb.nospace"));
        ui.showInfoFade(msg.toString());
    }

    /** Диалог настроек стройки юнитами (открывается по ПКМ на кнопке панели). */
    public static void showSettings(){
        BaseDialog dialog = new BaseDialog(arc.Core.bundle.get("gl.fd.usb.settings"));
        dialog.addCloseButton();

        Runnable[] rebuildRef = new Runnable[1];
        rebuildRef[0] = () -> {
            dialog.cont.clear();
            Table main = new Table();
            main.margin(10f);
            main.defaults().left();

            main.add("[accent]== " + arc.Core.bundle.get("gl.fd.usb.general") + " ==[]").padBottom(6f).row();

            main.check(arc.Core.bundle.get("gl.fd.usb.autoall"), autoMode, b -> {
                autoMode = b;
                Core.settings.put(keyAutoMode, b);
            }).padTop(3f).row();

            main.check(arc.Core.bundle.get("gl.fd.usb.autobreak"), autoBreak, b -> {
                autoBreak = b;
                Core.settings.put(keyAutoBreak, b);
            }).padTop(3f).row();

            main.check(arc.Core.bundle.get("gl.fd.usb.multi"), multiEnabled(), b -> {
                Core.settings.put(keyMulti, b);
            }).padTop(3f).row();

            main.check(arc.Core.bundle.get("gl.fd.usb.preview"), previewEnabled(), b -> {
                Core.settings.put(keyPreview, b);
            }).padTop(3f).row();

            // слайдер лимита юнитов
            int curMax = maxUnits();
            Label maxLabel = new Label(arc.Core.bundle.get("gl.fd.usb.max") + " [accent]" + curMax + "[]");
            Slider maxSlider = new Slider(1, maxUnitsCap, 1, false);
            maxSlider.setValue(curMax);
            maxSlider.moved(val -> {
                int v = Mathf.round(val);
                Core.settings.put(keyMaxUnits, v);
                maxLabel.setText(arc.Core.bundle.get("gl.fd.usb.max") + " [accent]" + v + "[]");
            });
            main.table(row -> {
                row.add(maxLabel).left().minWidth(270f).padRight(10f);
                row.add(maxSlider).width(220f);
            }).growX().padTop(6f).row();

            // слайдер целевого времени стройки
            int curTarget = Math.round(targetBuildSec());
            Label targetLabel = new Label(arc.Core.bundle.get("gl.fd.usb.target") + " [accent]" + arc.Core.bundle.format("gl.fd.seconds", curTarget) + "[]");
            Slider targetSlider = new Slider(5, 60, 5, false);
            targetSlider.setValue(curTarget);
            targetSlider.moved(val -> {
                int v = Mathf.round(val);
                Core.settings.put(keyTargetSec, v);
                targetLabel.setText(arc.Core.bundle.get("gl.fd.usb.target") + " [accent]" + arc.Core.bundle.format("gl.fd.seconds", v) + "[]");
            });
            main.table(row -> {
                row.add(targetLabel).left().minWidth(270f).padRight(10f);
                row.add(targetSlider).width(220f);
            }).growX().padTop(6f).row();

            main.image().color(Color.gray).fillX().height(2f).padTop(10f).padBottom(10f).row();

            main.add("[accent]== " + arc.Core.bundle.get("gl.fd.usb.types") + " ==[]").padBottom(6f).row();

            Seq<UnitType> builders = allBuilderTypes();
            main.table(grid -> {
                grid.defaults().left().pad(3f, 6f, 3f, 12f);
                int col = 0;
                for(UnitType u : builders){
                    grid.table(cell -> {
                        cell.check("", isUnitTypeEnabled(u), b -> setUnitTypeEnabled(u, b));
                        cell.image(u.uiIcon).size(24f).padRight(6f).scaling(Scaling.fit);
                        String moveTag = u.flying ? "" : u.canBoost ? " [gold](" + arc.Core.bundle.get("gl.fd.usb.boost") + ")[]" : " [cyan](" + arc.Core.bundle.get("gl.fd.usb.ground") + ")[]";
                        cell.add(u.localizedName + " [lightgray](" + Math.round(u.buildSpeed * 100f) + "%)[]" + moveTag).left();
                    }).left();
                    if(++col % 2 == 0) grid.row();
                }
            }).growX().row();

            main.table(btns -> {
                btns.defaults().height(36f).padRight(8f);
                btns.button(arc.Core.bundle.get("gl.fd.usb.onlypolymega"), Styles.flatt, () -> {
                    for(UnitType u : builders) setUnitTypeEnabled(u, u == UnitTypes.poly || u == UnitTypes.mega);
                    rebuildRef[0].run();
                }).width(190f);
                btns.button(arc.Core.bundle.get("gl.fd.usb.allflying"), Styles.flatt, () -> {
                    for(UnitType u : builders) setUnitTypeEnabled(u, u.flying);
                    rebuildRef[0].run();
                }).width(150f);
                btns.button(arc.Core.bundle.get("gl.fd.usb.enableall"), Styles.flatt, () -> {
                    for(UnitType u : builders) setUnitTypeEnabled(u, true);
                    rebuildRef[0].run();
                }).width(150f);
            }).padTop(8f).row();

            if(state.isGame()){
                main.image().color(Color.gray).fillX().height(2f).padTop(10f).padBottom(10f).row();
                main.label(() -> {
                    int rem = 0;
                    for(BuildGroup g : groups){
                        rem += Math.max(0, g.allPlans.size - g.done.size - g.skipped.size);
                    }
                    return arc.Core.bundle.format("gl.fd.usb.status", "[accent]" + jobs.size + "/" + maxUnits() + "[]", "[accent]" + rem + "[]");
                }).padBottom(6f).row();

                main.button(arc.Core.bundle.get("gl.fd.usb.cancelall"), Icon.cancel, Styles.flatt, () -> {
                    cancelAll();
                    rebuildRef[0].run();
                }).width(300f).height(40f).disabled(b -> !hasActiveWork()).row();
            }

            ScrollPane pane = new ScrollPane(main);
            pane.setFadeScrollBars(false);
            dialog.cont.add(pane).maxHeight(Core.graphics.getHeight() * 0.75f).growX();
        };

        rebuildRef[0].run();
        dialog.show();
    }

    /** Объём работы блока в секундах при скорости стройки 1.0 (с учётом правил карты). */
    static float blockWork(Block block){
        Team team = player.team();
        boolean instant = state.rules.instantBuild && (state.rules.infiniteResources || team.rules().infiniteResources);
        return blockWork(block, state.rules.buildCostMultiplier, state.rules.buildSpeed(team), instant);
    }

    /** Объём работы блока в секундах при скорости стройки 1.0. */
    public static float blockWork(@Nullable Block block, float costMult, float teamBuildSpeed, boolean instant){
        if(instant || block == null) return 0f;
        float speed = Math.max(teamBuildSpeed, 0.001f);
        return Math.max(0f, block.buildTime * costMult) / (60f * speed);
    }

    /** Оценочное время постройки блока одним юнитом со скоростью {@code buildSpeed}, в секундах. */
    public static float blockTime(float work, float buildSpeed){
        return work / Math.max(buildSpeed, 0.01f) + blockOverheadSec;
    }

    /** Нижняя оценка общего времени стройки схемы первыми {@code count} юнитами (в секундах). */
    public static float estimateMakespan(float totalWork, int blockCount, float[] unitSpeeds, int count){
        if(blockCount <= 0 || count <= 0) return 0f;
        int n = Math.min(count, unitSpeeds.length);
        float sumSpeed = 0f;
        for(int i = 0; i < n; i++) sumSpeed += Math.max(unitSpeeds[i], 0.01f);
        float overhead = Math.max(blockOverheadSec, blockCount * blockOverheadSec / Math.min(n, blockCount));
        return totalWork / sumSpeed + overhead;
    }

    /** Выбирает число юнитов с дефолтным лимитом {@link #defaultMaxUnits}. */
    public static int chooseUnitCount(float totalWork, int blockCount, float[] unitSpeeds, boolean multi, float targetSec){
        return chooseUnitCount(totalWork, blockCount, unitSpeeds, multi, targetSec, defaultMaxUnits);
    }

    /**
     * Выбирает сколько юнитов задействовать: добавляем юнитов (от самых быстрых),
     * пока оценочное время стройки превышает {@code targetSec} и добавление даёт заметный выигрыш.
     */
    public static int chooseUnitCount(float totalWork, int blockCount, float[] unitSpeeds, boolean multi, float targetSec, int maxLimit){
        int available = Math.min(unitSpeeds.length, Math.max(0, maxLimit));
        if(available <= 1 || !multi) return Math.min(1, available);

        int chosen = 1;
        float curTime = estimateMakespan(totalWork, blockCount, unitSpeeds, 1);
        while(chosen < available && curTime > targetSec){
            float nextTime = estimateMakespan(totalWork, blockCount, unitSpeeds, chosen + 1);
            if(curTime - nextTime < minSavingSec) break;
            chosen++;
            curTime = nextTime;
        }
        return chosen;
    }

    /**
     * Точное время завершения одного блока с работой {@code work}, когда к нему присоединяются
     * {@code count} юнитов в моменты {@code starts[i]} со скоростями {@code speeds[i]}.
     */
    public static float cooperativeFinishTime(float work, float[] starts, float[] speeds, int count){
        if(count <= 0) return Float.POSITIVE_INFINITY;
        int[] order = new int[count];
        for(int i = 0; i < count; i++) order[i] = i;
        for(int i = 1; i < count; i++){
            int key = order[i];
            float s = starts[key];
            int j = i - 1;
            while(j >= 0 && starts[order[j]] > s){
                order[j + 1] = order[j];
                j--;
            }
            order[j + 1] = key;
        }

        float t = starts[order[0]];
        float speed = 0f;
        float rem = work;
        for(int i = 0; i < count; i++){
            int idx = order[i];
            float nextStart = starts[idx];
            if(nextStart > t && speed > 0f){
                float done = (nextStart - t) * speed;
                if(done >= rem){
                    return t + rem / speed + blockOverheadSec;
                }
                rem -= done;
                t = nextStart;
            }else if(nextStart > t){
                t = nextStart;
            }
            speed += Math.max(speeds[idx], 0.01f);
        }
        return t + rem / speed + blockOverheadSec;
    }

    /**
     * Распределяет новые планы очереди по уже работающим (и только что добавленным) юнитам
     * с учётом их текущей загрузки {@code initialLoads} и скорости {@code unitSpeeds}.
     */
    public static Seq<Seq<BuildPlan>> distributeIncremental(Seq<BuildPlan> plans, float[] planWorks, float[] unitSpeeds, float[] initialLoads){
        int k = unitSpeeds.length;
        Seq<Seq<BuildPlan>> additions = new Seq<>(k);
        for(int i = 0; i < k; i++) additions.add(new Seq<BuildPlan>());
        if(plans.isEmpty() || k == 0) return additions;
        if(k == 1){
            additions.get(0).addAll(plans);
            return additions;
        }

        float[] load = java.util.Arrays.copyOf(initialLoads, k);
        float fastSpeed = 0.01f, sumSpeed = 0f, existingWork = 0f, pendingWork = 0f;
        int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
        int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
        for(int i = 0; i < k; i++){
            float s = Math.max(unitSpeeds[i], 0.01f);
            if(s > fastSpeed) fastSpeed = s;
            sumSpeed += s;
            existingWork += Math.max(0f, load[i]) * s;
        }
        for(int i = 0; i < plans.size; i++){
            pendingWork += planWorks[i];
            BuildPlan p = plans.get(i);
            if(p.x < minX) minX = p.x;
            if(p.x > maxX) maxX = p.x;
            if(p.y < minY) minY = p.y;
            if(p.y > maxY) maxY = p.y;
        }
        boolean alongX = maxX - minX >= maxY - minY;
        float targetTime = (existingWork + pendingWork) / sumSpeed
            + Math.max(blockOverheadSec, plans.size * blockOverheadSec / Math.min(k, plans.size));

        IntSeq coopIdx = new IntSeq();
        IntSeq normalIdx = new IntSeq();
        for(int i = 0; i < plans.size; i++){
            float w = planWorks[i];
            if(blockTime(w, fastSpeed) > targetTime * 1.05f && w / fastSpeed > minCoopBlockSec){
                coopIdx.add(i);
            }else{
                normalIdx.add(i);
            }
        }

        sortIndicesByWorkDesc(coopIdx, planWorks, plans, alongX);
        sortIndicesByWorkDesc(normalIdx, planWorks, plans, alongX);

        for(int idx = 0; idx < normalIdx.size; idx++){
            int p = normalIdx.get(idx);
            float w = planWorks[p];
            int bestU = 0;
            float bestProj = Float.POSITIVE_INFINITY;
            for(int u = 0; u < k; u++){
                float proj = load[u] + blockTime(w, unitSpeeds[u]);
                if(proj < bestProj){
                    bestProj = proj;
                    bestU = u;
                }
            }
            additions.get(bestU).add(plans.get(p));
            load[bestU] = bestProj;
        }

        for(int u = 0; u < k; u++){
            sortPlansSpatially(additions.get(u), alongX);
        }

        if(!coopIdx.isEmpty()){
            boolean[] used = new boolean[k];
            int[] assignedUnits = new int[k];
            float[] aStarts = new float[k];
            float[] aSpeeds = new float[k];
            for(int ci = 0; ci < coopIdx.size; ci++){
                int p = coopIdx.get(ci);
                float w = planWorks[p];
                boolean isLast = ci == coopIdx.size - 1;

                java.util.Arrays.fill(used, false);
                int aCount = 0;
                float curFinish = Float.POSITIVE_INFINITY;
                while(aCount < k){
                    int bestU = -1;
                    float bestFinish = curFinish;
                    for(int u = 0; u < k; u++){
                        if(used[u] || load[u] >= curFinish) continue;
                        aStarts[aCount] = load[u];
                        aSpeeds[aCount] = unitSpeeds[u];
                        float f = cooperativeFinishTime(w, aStarts, aSpeeds, aCount + 1);
                        if(bestU == -1 || f < bestFinish - 1e-4f
                            || (Math.abs(f - bestFinish) <= 1e-4f && unitSpeeds[u] > unitSpeeds[bestU])){
                            bestU = u;
                            bestFinish = f;
                        }
                    }
                    if(bestU == -1) break;
                    if(aCount > 0 && curFinish - bestFinish < 0.25f) break;

                    used[bestU] = true;
                    assignedUnits[aCount] = bestU;
                    aStarts[aCount] = load[bestU];
                    aSpeeds[aCount] = unitSpeeds[bestU];
                    aCount++;
                    curFinish = bestFinish;
                    if(!isLast && curFinish <= targetTime * 1.05f) break;
                }

                BuildPlan coopPlan = plans.get(p);
                for(int j = 0; j < aCount; j++){
                    int u = assignedUnits[j];
                    additions.get(u).add(coopPlan);
                    load[u] = curFinish;
                }
            }
        }

        return additions;
    }

    /**
     * Распределяет блоки схемы по юнитам для минимизации фактического времени стройки.
     * {@code unitSpeeds} ожидается отсортированным по убыванию скорости стройки (сначала самые быстрые).
     * Тяжёлые блоки, которые один юнит не успеет построить в целевое время, назначаются кооперативно
     * нескольким юнитам; остальные балансируются с учётом скорости каждого юнита и пространственной близости.
     */
    public static Seq<Seq<BuildPlan>> distributePlans(Seq<BuildPlan> plans, float[] planWorks, float[] unitSpeeds){
        int k = unitSpeeds.length;
        Seq<Seq<BuildPlan>> queues = new Seq<>(k);
        for(int i = 0; i < k; i++) queues.add(new Seq<BuildPlan>());
        if(plans.isEmpty() || k == 0) return queues;
        if(k == 1){
            queues.get(0).addAll(plans);
            return queues;
        }

        float totalWork = 0f;
        int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
        int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
        for(int i = 0; i < plans.size; i++){
            totalWork += planWorks[i];
            BuildPlan p = plans.get(i);
            if(p.x < minX) minX = p.x;
            if(p.x > maxX) maxX = p.x;
            if(p.y < minY) minY = p.y;
            if(p.y > maxY) maxY = p.y;
        }
        boolean alongX = maxX - minX >= maxY - minY;

        float fastSpeed = 0.01f, slowSpeed = Float.POSITIVE_INFINITY;
        for(int i = 0; i < k; i++){
            float s = Math.max(unitSpeeds[i], 0.01f);
            if(s > fastSpeed) fastSpeed = s;
            if(s < slowSpeed) slowSpeed = s;
        }
        float targetTime = estimateMakespan(totalWork, plans.size, unitSpeeds, k);

        IntSeq coopIdx = new IntSeq();
        IntSeq sigIdx = new IntSeq();
        IntSeq lightIdx = new IntSeq();
        for(int i = 0; i < plans.size; i++){
            float w = planWorks[i];
            if(blockTime(w, fastSpeed) > targetTime * 1.05f && w / fastSpeed > minCoopBlockSec){
                coopIdx.add(i);
            }else if(w / slowSpeed >= 0.5f){
                sigIdx.add(i);
            }else{
                lightIdx.add(i);
            }
        }

        sortIndicesByWorkDesc(coopIdx, planWorks, plans, alongX);
        sortIndicesByWorkDesc(sigIdx, planWorks, plans, alongX);
        sortIndicesSpatially(lightIdx, plans, alongX);

        float[] load = new float[k];
        float[] sumX = new float[k], sumY = new float[k];
        int[] sigCount = new int[k];

        if(!coopIdx.isEmpty()){
            //если есть тяжёлые кооперативные блоки: отдаём обычные блоки сначала самым медленным юнитам
            //в пределах targetTime (потерянная работа на накладных расходах минимальна у медленных юнитов),
            //оставляя быстрых юнитов свободными для мгновенного старта тяжёлых блоков
            for(int idx = 0; idx < sigIdx.size; idx++){
                int p = sigIdx.get(idx);
                float w = planWorks[p];
                int chosen = -1;
                for(int u = k - 1; u >= 0; u--){
                    if(load[u] + blockTime(w, unitSpeeds[u]) <= targetTime){
                        chosen = u;
                        break;
                    }
                }
                if(chosen == -1){
                    float best = Float.POSITIVE_INFINITY;
                    for(int u = 0; u < k; u++){
                        float proj = load[u] + blockTime(w, unitSpeeds[u]);
                        if(proj < best){
                            best = proj;
                            chosen = u;
                        }
                    }
                }
                queues.get(chosen).add(plans.get(p));
                load[chosen] += blockTime(w, unitSpeeds[chosen]);
            }

            int li = 0;
            for(int u = k - 1; u >= 0 && li < lightIdx.size; u--){
                while(li < lightIdx.size){
                    int p = lightIdx.get(li);
                    float dt = blockTime(planWorks[p], unitSpeeds[u]);
                    if(load[u] + dt > targetTime && u > 0) break;
                    queues.get(u).add(plans.get(p));
                    load[u] += dt;
                    li++;
                }
            }
            while(li < lightIdx.size){
                int p = lightIdx.get(li++);
                float w = planWorks[p];
                int bestU = 0;
                float best = Float.POSITIVE_INFINITY;
                for(int u = 0; u < k; u++){
                    float proj = load[u] + blockTime(w, unitSpeeds[u]);
                    if(proj < best){
                        best = proj;
                        bestU = u;
                    }
                }
                queues.get(bestU).add(plans.get(p));
                load[bestU] += blockTime(w, unitSpeeds[bestU]);
            }

            //сортируем эксклюзивные блоки каждого юнита по пространству перед добавлением кооперативных
            for(int u = 0; u < k; u++){
                sortPlansSpatially(queues.get(u), alongX);
            }

            //назначаем кооперативные блоки с точным расчётом времени завершения с учётом моментов прилёта юнитов
            boolean[] used = new boolean[k];
            int[] assignedUnits = new int[k];
            float[] aStarts = new float[k];
            float[] aSpeeds = new float[k];
            for(int ci = 0; ci < coopIdx.size; ci++){
                int p = coopIdx.get(ci);
                float w = planWorks[p];
                boolean isLast = ci == coopIdx.size - 1;

                java.util.Arrays.fill(used, false);
                int aCount = 0;
                float curFinish = Float.POSITIVE_INFINITY;

                while(aCount < k){
                    int bestU = -1;
                    float bestFinish = curFinish;
                    for(int u = 0; u < k; u++){
                        if(used[u] || load[u] >= curFinish) continue;
                        aStarts[aCount] = load[u];
                        aSpeeds[aCount] = unitSpeeds[u];
                        float f = cooperativeFinishTime(w, aStarts, aSpeeds, aCount + 1);
                        if(bestU == -1 || f < bestFinish - 1e-4f
                            || (Math.abs(f - bestFinish) <= 1e-4f && unitSpeeds[u] > unitSpeeds[bestU])){
                            bestU = u;
                            bestFinish = f;
                        }
                    }
                    if(bestU == -1) break;
                    if(aCount > 0 && curFinish - bestFinish < 0.25f) break;

                    used[bestU] = true;
                    assignedUnits[aCount] = bestU;
                    aStarts[aCount] = load[bestU];
                    aSpeeds[aCount] = unitSpeeds[bestU];
                    aCount++;
                    curFinish = bestFinish;
                    if(!isLast && curFinish <= targetTime * 1.05f) break;
                }

                BuildPlan coopPlan = plans.get(p);
                for(int j = 0; j < aCount; j++){
                    int u = assignedUnits[j];
                    queues.get(u).add(coopPlan);
                    load[u] = curFinish;
                }
            }
        }else{
            //кооперативных блоков нет: сначала распределяем значимые блоки (LPT с учётом скорости и близости)
            for(int idx = 0; idx < sigIdx.size; idx++){
                int p = sigIdx.get(idx);
                BuildPlan bp = plans.get(p);
                float w = planWorks[p];
                int bestU = 0;
                float bestProj = Float.POSITIVE_INFINITY;
                float bestDst2 = Float.POSITIVE_INFINITY;
                for(int u = 0; u < k; u++){
                    float proj = load[u] + blockTime(w, unitSpeeds[u]);
                    float dst2 = sigCount[u] > 0
                        ? Mathf.dst2(sumX[u] / sigCount[u], sumY[u] / sigCount[u], bp.x, bp.y)
                        : Float.POSITIVE_INFINITY;
                    if(proj < bestProj - 0.1f || (Math.abs(proj - bestProj) <= 0.1f && dst2 < bestDst2)){
                        bestProj = proj;
                        bestDst2 = dst2;
                        bestU = u;
                    }
                }
                queues.get(bestU).add(bp);
                load[bestU] = bestProj;
                sumX[bestU] += bp.x;
                sumY[bestU] += bp.y;
                sigCount[bestU]++;
            }

            //лёгкие блоки раздаём полосами вдоль длинной стороны, выравнивая итоговое время финиша всех юнитов
            if(!lightIdx.isEmpty()){
                float sumLightWork = 0f;
                for(int i = 0; i < lightIdx.size; i++) sumLightWork += planWorks[lightIdx.get(i)];
                float avgLightWork = sumLightWork / lightIdx.size;

                float lo = Float.POSITIVE_INFINITY, hi = 0f;
                for(int u = 0; u < k; u++){
                    if(load[u] < lo) lo = load[u];
                    if(load[u] > hi) hi = load[u];
                }
                hi += lightIdx.size * blockTime(avgLightWork, slowSpeed) + 1f;

                for(int it = 0; it < 24; it++){
                    float mid = (lo + hi) * 0.5f;
                    float capBlocks = 0f;
                    for(int u = 0; u < k; u++){
                        if(mid > load[u]){
                            capBlocks += (mid - load[u]) / blockTime(avgLightWork, unitSpeeds[u]);
                        }
                    }
                    if(capBlocks < lightIdx.size) lo = mid;
                    else hi = mid;
                }
                float finalTime = hi;

                IntSeq active = new IntSeq();
                for(int u = 0; u < k; u++){
                    if(load[u] < finalTime - 1e-4f) active.add(u);
                }
                if(active.isEmpty()){
                    for(int u = 0; u < k; u++) active.add(u);
                }

                //сортируем активных юнитов вдоль длинной оси по их центроидам, чтобы полосы легли рядом с их блоками
                float[] anchor = new float[k];
                float spanMin = alongX ? minX : minY;
                float spanMax = alongX ? maxX : maxY;
                int noSigTotal = 0;
                for(int i = 0; i < active.size; i++){
                    if(sigCount[active.get(i)] == 0) noSigTotal++;
                }
                int noSigSeen = 0;
                for(int i = 0; i < active.size; i++){
                    int u = active.get(i);
                    if(sigCount[u] > 0){
                        anchor[u] = (alongX ? sumX[u] : sumY[u]) / sigCount[u];
                    }else{
                        float frac = (noSigSeen + 0.5f) / Math.max(1, noSigTotal);
                        anchor[u] = Mathf.lerp(spanMin, spanMax, frac);
                        noSigSeen++;
                    }
                }
                for(int i = 1; i < active.size; i++){
                    int key = active.get(i);
                    float a = anchor[key];
                    int j = i - 1;
                    while(j >= 0 && anchor[active.get(j)] > a){
                        active.set(j + 1, active.get(j));
                        j--;
                    }
                    active.set(j + 1, key);
                }

                int li = 0;
                for(int ai = 0; ai < active.size && li < lightIdx.size; ai++){
                    int u = active.get(ai);
                    boolean lastActive = ai == active.size - 1;
                    while(li < lightIdx.size){
                        int p = lightIdx.get(li);
                        float dt = blockTime(planWorks[p], unitSpeeds[u]);
                        if(!lastActive && load[u] + dt > finalTime && (load[u] + dt - finalTime) > (finalTime - load[u])){
                            break;
                        }
                        queues.get(u).add(plans.get(p));
                        load[u] += dt;
                        li++;
                    }
                }
            }

            for(int u = 0; u < k; u++){
                sortPlansSpatially(queues.get(u), alongX);
            }
        }

        return queues;
    }

    private static void sortIndicesByWorkDesc(IntSeq indices, float[] planWorks, Seq<BuildPlan> plans, boolean alongX){
        Integer[] boxed = new Integer[indices.size];
        for(int i = 0; i < indices.size; i++) boxed[i] = indices.get(i);
        java.util.Arrays.sort(boxed, (a, b) -> {
            int cmp = Float.compare(planWorks[b], planWorks[a]);
            if(cmp != 0) return cmp;
            return compareSpatial(plans.get(a), plans.get(b), alongX);
        });
        for(int i = 0; i < boxed.length; i++) indices.set(i, boxed[i]);
    }

    private static void sortIndicesSpatially(IntSeq indices, Seq<BuildPlan> plans, boolean alongX){
        Integer[] boxed = new Integer[indices.size];
        for(int i = 0; i < indices.size; i++) boxed[i] = indices.get(i);
        java.util.Arrays.sort(boxed, (a, b) -> compareSpatial(plans.get(a), plans.get(b), alongX));
        for(int i = 0; i < boxed.length; i++) indices.set(i, boxed[i]);
    }

    private static void sortPlansSpatially(Seq<BuildPlan> list, boolean alongX){
        if(list.size <= 1) return;
        list.sort((a, b) -> compareSpatial(a, b, alongX));
    }

    private static int compareSpatial(BuildPlan a, BuildPlan b, boolean alongX){
        return alongX
            ? (a.x != b.x ? Integer.compare(a.x, b.x) : Integer.compare(a.y, b.y))
            : (a.y != b.y ? Integer.compare(a.y, b.y) : Integer.compare(a.x, b.x));
    }

    static boolean isDone(BuildPlan plan){
        Tile tile = world.tile(plan.x, plan.y);
        if(plan.breaking){
            return tile == null || tile.block() == Blocks.air || !Build.validBreak(player.team(), plan.x, plan.y);
        }
        return tile != null && tile.build != null && tile.block() == plan.block
            && tile.build.tileX() == plan.x && tile.build.tileY() == plan.y
            && (!plan.block.rotate || tile.build.rotation == plan.rotation);
    }

    static float remainingWork(BuildPlan plan){
        if(plan.breaking){
            Tile tile = world.tile(plan.x, plan.y);
            if(tile == null || tile.block() == Blocks.air) return 0f;
            if(tile.build instanceof ConstructBuild cb && cb.current != null){
                return blockWork(cb.current) * Mathf.clamp(cb.progress);
            }
            return blockWork(tile.block());
        }
        float w = blockWork(plan.block);
        Building build = world.build(plan.x, plan.y);
        if(build instanceof ConstructBuild cb && cb.current == plan.block){
            w *= Mathf.clamp(1f - cb.progress);
        }
        return w;
    }

    static boolean controlledBy(@Nullable Unit unit, int procPos){
        return unit != null && unit.controller() instanceof LogicAI lai && lai.controller != null && lai.controller.isValid() && lai.controller.pos() == procPos;
    }

    /**
     * Свободные юниты-строители разрешённых типов: не игрок, не под RTS-командой
     * и не под процессором с ненулевым флагом. Сортировка по убыванию buildSpeed, внутри - по близости к точке.
     */
    static Seq<Unit> findFreeUnits(float x, float y){
        Seq<Unit> result = new Seq<>();
        for(Unit u : player.team().data().units){
            if(!isUnitTypeEnabled(u.type)) continue;
            if(!u.isValid() || u.isPlayer()) continue;
            if(u.controller() instanceof CommandAI ai && ai.hasCommand()) continue;
            if(u.controller() instanceof LogicAI && u.flag != 0) continue;
            result.add(u);
        }
        result.sort((a, b) -> {
            int spd = Float.compare(b.type.buildSpeed, a.type.buildSpeed);
            return spd != 0 ? spd : Float.compare(a.dst2(x, y), b.dst2(x, y));
        });
        return result;
    }

    /** Неинтерактивное превью невыстроенных блоков активных строек юнитами. */
    private static void drawPlans(){
        if(!state.isGame() || groups.isEmpty() || !previewEnabled()) return;

        Team team = player.team();
        Core.camera.bounds(Tmp.r3);
        Draw.z(Layer.plans);

        for(BuildGroup group : groups){
            for(BuildPlan plan : group.allPlans){
                if(group.done.contains(plan) || group.skipped.contains(plan) || isDone(plan)) continue;
                Building build = world.build(plan.x, plan.y);
                if(plan.breaking){
                    if(build instanceof ConstructBuild cb && !cb.wasConstructing) continue;
                    Tile tile = world.tile(plan.x, plan.y);
                    if(tile != null && tile.block().bounds(plan.x, plan.y, Tmp.r2).overlaps(Tmp.r3)){
                        control.input.drawBreaking(plan);
                    }
                    continue;
                }
                if(build instanceof ConstructBuild cb && cb.current == plan.block) continue;

                plan.animScale = 1f;
                boolean valid = Build.validPlace(plan.block, team, plan.x, plan.y, plan.rotation);
                plan.block.drawPlan(plan, group.allPlans, valid, 0.6f);
            }

            for(BuildPlan plan : group.allPlans){
                if(plan.breaking || group.done.contains(plan) || group.skipped.contains(plan) || isDone(plan)) continue;
                Building build = world.build(plan.x, plan.y);
                if(build instanceof ConstructBuild cb && cb.current == plan.block) continue;

                if(Tmp.r2.setCentered(plan.drawx(), plan.drawy(), plan.block.planConfigClipSize()).overlaps(Tmp.r3)){
                    Draw.mixcol(Color.white, 0.24f + Mathf.absin(Time.globalTime, 6f, 0.28f));
                    Draw.alpha(0.6f);
                    plan.block.drawPlanConfigTop(plan, group.allPlans);
                    Draw.reset();
                }
            }
        }
        Draw.reset();
    }

    /** Свободные тайлы под микропроцессоры поближе к игроку, не на месте схемы и не на чужих планах. */
    static Seq<Point2> findProcessorSpots(Seq<BuildPlan> plans, int maxCount){
        Seq<Point2> result = new Seq<>();
        if(maxCount <= 0) return result;
        Block proc = Blocks.microProcessor;
        int px = player.tileX(), py = player.tileY();
        for(int r = 1; r <= 10; r++){
            for(int dx = -r; dx <= r; dx++){
                for(int dy = -r; dy <= r; dy++){
                    if(Math.max(Math.abs(dx), Math.abs(dy)) != r) continue;
                    int x = px + dx, y = py + dy;
                    if(!Build.validPlace(proc, player.team(), x, y, 0)) continue;
                    if(plans.contains(p -> p.bounds(Tmp.r1).contains(x * tilesize, y * tilesize))) continue;
                    if(activeGroupPlanAt(x, y)) continue;
                    if(jobs.contains(j -> j.procX == x && j.procY == y)) continue;
                    if(result.contains(p -> p.x == x && p.y == y)) continue;
                    if(playerPlan(p -> p.bounds(Tmp.r1).contains(x * tilesize, y * tilesize))) continue;
                    result.add(new Point2(x, y));
                    if(result.size >= maxCount) return result;
                }
            }
        }
        return result;
    }

    static boolean activeGroupPlanAt(int x, int y){
        float wx = x * tilesize, wy = y * tilesize;
        for(BuildGroup group : groups){
            for(BuildPlan plan : group.allPlans){
                if(plan.block == null || group.done.contains(plan) || group.skipped.contains(plan)) continue;
                if(plan.bounds(Tmp.r1).contains(wx, wy)) return true;
            }
        }
        return false;
    }

    static boolean playerPlan(Boolf<BuildPlan> pred){
        if(player.unit() == null) return false;
        for(BuildPlan plan : player.unit().plans){
            if(pred.get(plan)) return true;
        }
        return false;
    }

    /** Общее состояние всех процессоров, запущенных для одной схемы: конфиги без дублей, превью и взаимная помощь. */
    private static class BuildGroup{
        final Seq<BuildPlan> allPlans;
        final boolean holdAtEnd;
        final Seq<Job> jobs = new Seq<>();
        final ObjectSet<BuildPlan> done = new ObjectSet<>();
        final ObjectSet<BuildPlan> skipped = new ObjectSet<>();

        BuildGroup(Seq<BuildPlan> allPlans, boolean holdAtEnd){
            this.allPlans = allPlans;
            this.holdAtEnd = holdAtEnd;
        }

        boolean hasActiveJobs(){
            for(Job j : jobs){
                if(j.phase != Job.Phase.cleanup) return true;
            }
            return false;
        }

        void markDone(BuildPlan plan){
            if(done.add(plan)){
                skipped.remove(plan);
                if(!plan.breaking && plan.config != null && !(plan.config instanceof Content)){
                    ClientVars.configs.add(new ConfigRequest(plan.x, plan.y, plan.config));
                }
            }
        }

        void markSkipped(BuildPlan plan){
            if(!done.contains(plan)) skipped.add(plan);
        }

        int countAssigned(BuildPlan plan){
            int count = 0;
            for(Job j : jobs){
                if(j.phase != Job.Phase.cleanup && j.remaining.contains(plan, true)) count++;
            }
            return count;
        }

        float assignedSpeed(BuildPlan plan){
            float speed = 0f;
            for(Job j : jobs){
                if(j.phase != Job.Phase.cleanup && j.remaining.contains(plan, true)){
                    speed += Math.max(j.type.buildSpeed, 0.01f);
                }
            }
            return Math.max(speed, 0.01f);
        }

        void onJobFinished(Job job, boolean showSummary){
            jobs.remove(job, true);
            if(jobs.isEmpty()){
                if(this == autoGroup){
                    if(!autoPending.isEmpty()) return;
                    autoGroup = null;
                }
                groups.remove(this, true);
                if(showSummary && allPlans.size > 0){
                    String msg = arc.Core.bundle.format("gl.fd.usb.finished", done.size + "/" + allPlans.size);
                    if(skipped.size > 0) msg += ", " + arc.Core.bundle.format("gl.fd.usb.skipped", skipped.size);
                    ui.showInfoFade(msg);
                }
            }
        }
    }

    private static class Job{
        enum Phase{placing, building, cleanup}

        final BuildGroup group;
        final Seq<BuildPlan> remaining;
        final int procX, procY, procPos;
        /** Флаг, которым процессор метит своего юнита: @mapw * @thisy + @thisx. */
        final double flag;
        final UnitType type;
        final ObjectSet<BuildPlan> programmed = new ObjectSet<>();
        /** Юнит, которого забрал процессор; null, пока не нашли его по флагу. */
        @Nullable Unit unit;
        Phase phase = Phase.placing;
        String program;

        @Nullable BuildPlan current;
        float currentProgress, lastChange, unitMissingSince;

        Job(BuildGroup group, Seq<BuildPlan> plans, UnitType type, int procX, int procY){
            this.group = group;
            this.remaining = plans;
            this.type = type;
            this.procX = procX;
            this.procY = procY;
            this.procPos = Point2.pack(procX, procY);
            this.flag = (double)world.width() * procY + procX;

            program = buildProgram();
            BuildPlan procPlan = new BuildPlan(procX, procY, 0, Blocks.microProcessor, compressed());
            player.unit().addBuild(procPlan);
        }

        /** @return true, когда стройка закончена или прервана. */
        boolean update(){
            Building proc = world.build(procX, procY);
            boolean procAlive = proc instanceof LogicBuild && proc.team == player.team() && proc.tileX() == procX && proc.tileY() == procY;

            switch(phase){
                case placing -> {
                    if(procAlive){
                        phase = Phase.building;
                        unitMissingSince = Time.time;
                        if(!program.equals(((LogicBuild)proc).code)) sendProgram();
                        return false;
                    }
                    boolean constructing = proc instanceof ConstructBuild cb && cb.current == Blocks.microProcessor;
                    boolean planned = playerPlan(p -> p.x == procX && p.y == procY && !p.breaking);
                    if(!constructing && !planned){
                        group.onJobFinished(this, false);
                        ui.showInfoFade(arc.Core.bundle.get("gl.fd.usb.noproc"));
                        return true;
                    }
                }
                case building -> {
                    if(!procAlive){
                        group.onJobFinished(this, false);
                        ui.showInfoFade(arc.Core.bundle.get("gl.fd.usb.proclost"));
                        return true;
                    }
                    return updateBuilding();
                }
                case cleanup -> {
                    return updateCleanup(proc, procAlive);
                }
            }
            return false;
        }

        boolean updateBuilding(){
            //убираем построенное и досылаем конфиги, которые ucontrol build не умеет (по разу на блок)
            for(int i = remaining.size - 1; i >= 0; i--){
                BuildPlan plan = remaining.get(i);
                if(!isDone(plan)) continue;
                remaining.remove(i);
                group.markDone(plan);
            }

            //проверяем своего юнита раньше, чем решать помогать ли другим задачам
            Unit flagged = player.team().data().units.find(u -> u.isValid() && u.type == type && u.flag == flag);

            if(remaining.isEmpty()){
                if(flagged != null){
                    unit = flagged;
                    if(tryAssist()) return false;
                }
                phase = Phase.cleanup;
                lastChange = Time.time;
                currentProgress = -1f;
                current = null;
                setProgram(buildProgram());
                return false;
            }

            //юнит погиб - перезапускаем код, заголовок заберёт нового свободного;
            //процессор долго никого не нашёл (например, не было свободных) - тоже перезапуск
            if(flagged == null){
                if(unit != null || Time.time - unitMissingSince > unitWaitTime){
                    unit = null;
                    unitMissingSince = Time.time;
                    sendProgram();
                }
                return false;
            }
            unit = flagged;

            BuildPlan first = remaining.first();
            //текущая порция кода кончилась - заливаем следующую
            if(!programmed.contains(first)){
                setProgram(buildProgram());
                return false;
            }

            //блок, по которому нет прогресса, когда юнит рядом, пропускаем (нет ресурсов, место заняли и т.п.)
            float progress = progressAt(first);
            if(first != current || progress != currentProgress || !unit.within(first.drawx(), first.drawy(), unit.type.buildRange)){
                current = first;
                currentProgress = progress;
                lastChange = Time.time;
            }else if(Time.time - lastChange > stuckTime){
                remaining.remove(first);
                group.markSkipped(first);
                current = null;
                setProgram(buildProgram());
            }
            return false;
        }

        /** Оценка оставшегося времени работы этой задачи с учётом уже помогающих ей юнитов. */
        float estimatedRemainingTime(){
            float sum = 0f;
            for(int i = 0; i < remaining.size; i++){
                BuildPlan plan = remaining.get(i);
                if(isDone(plan)) continue;
                float w = remainingWork(plan);
                sum += w / group.assignedSpeed(plan) + blockOverheadSec;
            }
            return sum;
        }

        /**
         * Когда своя очередь пуста, пробуем помочь самой загруженной задаче группы:
         * либо присоединиться к её тяжёлому блоку кооперативно, либо забрать часть хвоста её очереди.
         */
        boolean tryAssist(){
            if(group.jobs.size <= 1) return false;

            Job busiest = null;
            float maxRemTime = minAssistSec;
            for(Job other : group.jobs){
                if(other == this || other.phase == Phase.cleanup || other.remaining.isEmpty()) continue;
                float remTime = other.estimatedRemainingTime();
                if(remTime > maxRemTime){
                    maxRemTime = remTime;
                    busiest = other;
                }
            }
            if(busiest == null) return false;

            BuildPlan heaviest = null;
            float heaviestTime = 0f;
            for(int i = 0; i < busiest.remaining.size; i++){
                BuildPlan plan = busiest.remaining.get(i);
                if(isDone(plan) || group.skipped.contains(plan)) continue;
                float t = remainingWork(plan) / group.assignedSpeed(plan) + blockOverheadSec;
                if(t > heaviestTime){
                    heaviestTime = t;
                    heaviest = plan;
                }
            }
            if(heaviest == null) return false;

            //случай 1: у самой загруженной задачи есть тяжёлый блок или осталось 1-2 блока -> помогаем кооперативно
            if(heaviestTime >= minCoopAssistSec || busiest.remaining.size <= 2){
                remaining.add(heaviest);
                for(int i = 0; i < busiest.remaining.size; i++){
                    BuildPlan plan = busiest.remaining.get(i);
                    if(plan == heaviest || isDone(plan) || group.skipped.contains(plan)) continue;
                    float t = remainingWork(plan) / group.assignedSpeed(plan) + blockOverheadSec;
                    if(t >= minCoopAssistSec) remaining.add(plan);
                }
                current = null;
                currentProgress = -1f;
                lastChange = Time.time;
                setProgram(buildProgram());
                return true;
            }

            //случай 2: много некрупных блоков -> забираем долю с хвоста пропорционально скоростям,
            //не перегружая медленного юнита дольше оставшегося времени busiest
            float mySpeed = Math.max(type.buildSpeed, 0.01f);
            float otherSpeed = Math.max(busiest.type.buildSpeed, 0.01f);
            float targetStealTime = maxRemTime * (mySpeed / (mySpeed + otherSpeed));
            float stolenTime = 0f;
            for(int i = busiest.remaining.size - 1; i >= 1 && stolenTime < targetStealTime; i--){
                BuildPlan plan = busiest.remaining.get(i);
                if(isDone(plan) || group.skipped.contains(plan)) continue;
                if(group.countAssigned(plan) > 1) continue;
                float dt = blockTime(remainingWork(plan), mySpeed);
                if(stolenTime + dt >= maxRemTime * 0.9f) continue;
                busiest.remaining.remove(i);
                remaining.add(plan);
                stolenTime += dt;
            }

            if(remaining.isEmpty()) return false;
            remaining.reverse();
            current = null;
            currentProgress = -1f;
            lastChange = Time.time;
            setProgram(buildProgram());
            return true;
        }

        boolean updateCleanup(Building proc, boolean procAlive){
            boolean exists = procAlive || (proc instanceof ConstructBuild cb && cb.tileX() == procX && cb.tileY() == procY);
            if(!exists){
                group.onJobFinished(this, true);
                return true;
            }

            float progress = proc instanceof ConstructBuild cb ? cb.progress : -1f;
            if(progress != currentProgress){
                currentProgress = progress;
                lastChange = Time.time;
            }

            //юнит отпущен (или потерял процессор на начале сноса) и прогресса нет, либо снос застрял - ломает игрок
            boolean released = !controlledBy(unit, procPos) && Time.time - lastChange > 2f * 60f;
            if(released || Time.time - lastChange > cleanupTime){
                if(player.unit() != null) player.unit().addBuild(new BuildPlan(procX, procY));
                group.onJobFinished(this, true);
                ui.showInfoFade(arc.Core.bundle.get("gl.fd.usb.procbreak"));
                return true;
            }
            return false;
        }

        float progressAt(BuildPlan plan){
            Building build = world.build(plan.x, plan.y);
            return build instanceof ConstructBuild cb ? cb.progress : -1f;
        }

        void setProgram(String code){
            if(code.equals(program)) return;
            program = code;
            sendProgram();
        }

        void sendProgram(){
            ClientVars.configs.add(new ConfigRequest(procX, procY, compressed()));
        }

        byte[] compressed(){
            return LogicBlock.compress(program, new Seq<>());
        }

        private void appendMove(StringBuilder code, int x, int y, float radius){
            if(type.flying || type.canBoost){
                code.append("ucontrol approach ").append(x).append(' ').append(y).append(' ').append(radius).append(" 0 0\n");
            }else{
                code.append("ucontrol pathfind ").append(x).append(' ').append(y).append(" 0 0 0\n");
            }
        }

        /**
         * Код: бинд юнита (свой - по флагу, иначе первый свободный, которого метим флагом),
         * затем по 4 инструкции на блок; в последней порции - снос процессора.
         * Код перезаливается (порции, пропуски, снос), и переменные при этом сбрасываются, поэтому
         * сначала полный круг ubind ищет уже помеченного юнита и только потом забираем свободного.
         */
        String buildProgram(){
            StringBuilder code = new StringBuilder();
            code.append("sensor uDead @unit @dead\n");
            code.append("jump 11 strictEqual uDead false\n");
            code.append("op mul Flag @mapw @thisy\n");
            code.append("op add Flag Flag @thisx\n");
            //круг по всем юнитам типа: ищем своего по флагу, пока ubind не вернётся к первому
            code.append("ubind @").append(type.name).append('\n');
            code.append("set first @unit\n");
            code.append("sensor uFlag @unit @flag\n");
            code.append("jump 18 equal uFlag Flag\n");
            code.append("ubind @").append(type.name).append('\n');
            code.append("jump 6 notEqual @unit first\n");
            //своего нет - забираем свободного и метим флагом
            code.append("ubind @").append(type.name).append('\n');
            code.append("sensor uCont @unit @controlled\n");
            code.append("jump 10 greaterThan uCont 1\n");
            code.append("sensor uFlag @unit @flag\n");
            code.append("jump 18 equal uFlag Flag\n");
            code.append("jump 17 equal uCont null\n");
            code.append("jump 10 notEqual uFlag 0\n");
            code.append("ucontrol flag Flag 0 0 0 0\n");
            int line = 18;
            if(type.canBoost){
                code.append("ucontrol boost 1 0 0 0 0\n");
                line++;
            }

            programmed.clear();
            int count = Math.min(chunkSize, remaining.size);
            for(int i = 0; i < count; i++){
                BuildPlan plan = remaining.get(i);
                programmed.add(plan);
                appendMove(code, plan.x, plan.y, approachRadius);
                if(plan.breaking){
                    code.append("ucontrol deconstruct ").append(plan.x).append(' ').append(plan.y).append(" 0 0 0\n");
                    code.append("ucontrol getBlock ").append(plan.x).append(' ').append(plan.y).append(" type building floor 0\n");
                    code.append("jump ").append(line).append(" notEqual type @air\n");
                }else{
                    String block = "@" + plan.block.name;
                    String config = plan.config instanceof MappableContent m ? "@" + m.name : "null";
                    code.append("ucontrol build ").append(plan.x).append(' ').append(plan.y).append(' ').append(block).append(' ').append(plan.rotation).append(' ').append(config).append('\n');
                    code.append("ucontrol getBlock ").append(plan.x).append(' ').append(plan.y).append(" type building floor 0\n");
                    code.append("jump ").append(line).append(" notEqual type ").append(block).append('\n');
                }
                line += 4;
            }

            if(count > 0 && (count < remaining.size || group.holdAtEnd)){
                //порция кончилась или группа мульти/авто - держим юнита с флагом у последнего блока,
                //пока клиент не зальёт следующую порцию, не перенаправит на помощь или не переведёт в cleanup
                BuildPlan last = remaining.get(count - 1);
                appendMove(code, last.x, last.y, approachRadius);
                code.append("jump ").append(line).append(" always 0 0\n");
                return code.toString();
            }

            code.append("ucontrol flag 0 0 0 0 0\n");
            line++;
            if(state.rules.logicUnitDeconstruct){
                code.append("set start @time\n");
                line++;
                appendMove(code, procX, procY, 3f);
                code.append("ucontrol deconstruct ").append(procX).append(' ').append(procY).append(" 0 0 0\n");
                code.append("op sub elapsed @time start\n");
                code.append("jump ").append(line).append(" lessThan elapsed 15000\n");
            }
            if(type.canBoost){
                code.append("ucontrol boost 0 0 0 0 0\n");
            }
            code.append("ucontrol stop 0 0 0 0 0\n");
            code.append("ucontrol unbind 0 0 0 0 0\n");
            code.append("stop\n");
            return code.toString();
        }
    }
}
