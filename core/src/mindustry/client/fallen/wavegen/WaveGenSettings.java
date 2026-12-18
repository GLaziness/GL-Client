package mindustry.client.fallen.wavegen;

import arc.*;
import arc.util.*;
import arc.util.serialization.*;

/** Все настройки генератора волн. Хранятся одной JSON-строкой в Core.settings. */
public class WaveGenSettings{
    public static final String settingsKey = "wavegen-settings";
    /** Контрольные точки целевой кривой, минуты. */
    public static final float[] curveMinutes = {0, 30, 60, 90, 120, 150, 180};
    /** Границы фаз для долей воздух/флот, минуты: 0-30, 30-60 ... 150+. */
    public static final int phases = 6;

    // --- основное
    public long seed = 1;
    /** -1 авто, 0 маленькая, 1 средняя, 2 большая. */
    public int mapClass = -1;
    /** Дополнить существующие волны карты вместо замены. */
    public boolean append = false;
    /** До какой минуты строить волны. */
    public float untilMinute = 210;

    // --- целевая кривая (давление HP/мин для большой карты)
    public float[] curve = {2000, 15000, 80000, 400000, 1500000, 4000000, 10000000};
    public float mediumMul = 0.5f, smallMul = 0.25f;
    public boolean geometric = true;

    // --- интервалы волн по времени
    public boolean useSchedule = true;
    /** Базовый интервал, с. -1 — брать waveSpacing карты. */
    public float baseSpacing = -1;
    /** Точки графика интервала: минута -> секунды (-1 = базовый). Между точками линейно. */
    public float[] scheduleMinutes = {50, 90, 120, 180};
    public float[] scheduleSeconds = {-1, 10, 5, 2};

    // --- пул юнитов
    /** Порядок как в WaveGenerator.trees. */
    public boolean[] treeEnabled = {true, true, true, true, false, true, true, true, true, true};
    public float[] treeWeight = {1f, 0.8f, 0.8f, 1f, 0.3f, 1f, 0.6f, 1f, 1f, 1f};
    public boolean erekir = false;
    public String[] disabledUnits = {};

    // --- тиры
    /** С какой минуты появляется T1..T5. */
    public float[] tierUnlock = {0, 25, 55, 90, 125};
    /** Сколько минут тир вводится одиночными юнитами, прежде чем стать основным. */
    public float tierRamp = 15;

    // --- состав
    public float[] airShare = {0.15f, 0.2f, 0.25f, 0.3f, 0.3f, 0.35f};
    public float[] navalShare = {0.1f, 0.15f, 0.15f, 0.2f, 0.2f, 0.2f};
    public boolean airOnly = false;

    // --- мелочь: группа младших тиров в каждом сегменте, по фазам (0-30, 30-60 ... 150+)
    /** Доля веса волны на мелочь (0 — выкл.). */
    public float[] swarmShare = {0.2f, 0.2f, 0.2f, 0.2f, 0.2f, 0.2f};
    /** Минимум юнитов мелочи в волне (сумма по всем точкам), даже если по доле веса выходит меньше. */
    public int[] swarmMin = {10, 15, 20, 25, 30, 30};
    /** Самый старший тир мелочи (1..5). */
    public int[] swarmTier = {1, 2, 2, 3, 3, 3};
    /** Доля лимита юнитов волны, которую может занять мелочь (общая для всех фаз). */
    public float swarmUnits = 0.6f;

    // --- боссы
    public boolean bosses = true;
    public float bossFrom = 45, bossEvery = 20;
    public int bossTierMin = 4, bossTierMax = 5;
    /** Доп. вес волны-босса относительно цели волны. */
    public float bossWeight = 1f;
    /** Минимальный щит босса, × его HP (с учётом множителя статуса boss). */
    public float bossShieldHp = 0.5f;
    public boolean bossEscort = true;

    // --- особые волны
    public float specialFrom = 20;
    /** Особых волн в час. */
    public float specialPerHour = 3;
    public boolean rush = true, airRaid = true, navalRaid = true;
    /** Доп. вес особой волны относительно цели. */
    public float specialWeight = 0.8f;
    /** Шанс передышки после особой волны/босса и её длина в волнах. */
    public float breatherChance = 0.5f;
    public int breatherWaves = 3;

    // --- щиты
    public float shieldFrom = 40;
    /** Базовый щит юнита, × его HP, на shieldFrom и на 3:00 (между ними линейно). По нему решается, сколько веса
     * брать количеством, а сколько щитом. */
    public float shieldStartHp = 0.05f, shieldEndHp = 0.4f;
    /** Максимальный щит юнита, × его HP. Щит растёт до него, когда количество упёрлось в лимит юнитов. */
    public float shieldMaxHp = 3f;

    // --- статусы: шанс на группу и с какой минуты (порядок как WaveGenerator.statusNames)
    public float[] statusChance = {0.15f, 0.1f, 0.1f, 0f};
    public float[] statusFrom = {30, 60, 20, 90};

    // --- payload
    public float payloadChance = 0.15f, payloadFrom = 60;
    /** Самый старший тир груза (1..5); ещё ограничен тиром волны и вместимостью перевозчика. */
    public int payloadTier = 5;
    /** На карте стоит процессор выгрузки (payload-drop.mlog). Без него волны груз не выгружают и он пропадает
     * вместе с перевозчиком: payload не генерируется и не засчитывается в вес. */
    public boolean payloadDrop = false;

    // --- направления
    public boolean directions = true;
    /** Доля групп, привязанных к конкретной точке спавна. */
    public float directionShare = 0.4f;

    // --- кто может выходить с каждого спавна (по позиции точки)
    public SpawnRule[] spawnRules = {};
    /** Юниту разрешено несколько точек, но не все: false — чередовать по одной, true — копия группы на каждой. */
    public boolean spawnDuplicate = false;
    /** Строго поровну по точкам: каждая группа выходит со всех разрешённых ей точек одинаково
     * (без чередования направлений и без «одной точки» для лёгких групп). */
    public boolean evenSpawns = false;

    public static class SpawnRule{
        public int pos;
        public String[] disabled = {};
    }

    // --- случайность
    /** Отклонение уровня сегмента от кривой, ±доля. */
    public float noise = 0.15f;
    /** Доля веса, которая идёт «пилой» (группы через волну). */
    public float saw = 0.3f;
    /** Порог предупреждения о скачке веса между соседними волнами (доля). */
    public float maxJump = 1.5f;

    // --- лимиты
    public int maxGroups = 60;
    public int maxUnitsWave = 120;
    public int maxAlive = 400;
    /** Сколько секунд в среднем живёт юнит (для оценки живых одновременно). */
    public float unitLifetime = 60;
    /** Порог предупреждения об отклонении от цели (доля). */
    public float deviationWarn = 0.3f;

    public static WaveGenSettings load(){
        return load(settingsKey);
    }

    /** Ключ настроек карты по её имени; null — у карты нет имени (тогда настройки общие). */
    public static @Nullable String mapKey(String mapName){
        String name = mapName == null ? "" : mapName.trim();
        return name.isEmpty() ? null : settingsKey + "-map-" + name;
    }

    public static boolean hasMap(String mapName){
        String key = mapKey(mapName);
        return key != null && Core.settings.has(key);
    }

    /** Настройки карты, если запомнены, иначе последние использованные. */
    public static WaveGenSettings loadFor(String mapName){
        return hasMap(mapName) ? load(mapKey(mapName)) : load();
    }

    /** Сохраняет как последние использованные и, если у карты есть имя, — для этой карты. */
    public void saveFor(String mapName){
        save();
        String key = mapKey(mapName);
        if(key != null) Core.settings.put(key, json().toJson(this));
    }

    public static void forgetMap(String mapName){
        String key = mapKey(mapName);
        if(key != null) Core.settings.remove(key);
    }

    static WaveGenSettings load(String key){
        String str = Core.settings.getString(key, null);
        WaveGenSettings def = new WaveGenSettings();
        if(str == null) return def;
        try{
            WaveGenSettings s = json().fromJson(WaveGenSettings.class, str);
            s.fixArrays(def);
            return s;
        }catch(Throwable e){
            Log.err("wavegen: bad settings", e);
            return def;
        }
    }

    public void save(){
        Core.settings.put(settingsKey, json().toJson(this));
    }

    public WaveGenSettings copy(){
        WaveGenSettings s = json().fromJson(WaveGenSettings.class, json().toJson(this));
        s.fixArrays(new WaveGenSettings());
        return s;
    }

    /** Старые/битые сохранения: массивы неверной длины заменяются значениями по умолчанию. */
    void fixArrays(WaveGenSettings def){
        if(curve == null || curve.length != def.curve.length) curve = def.curve;
        if(treeEnabled == null || treeEnabled.length != def.treeEnabled.length) treeEnabled = def.treeEnabled;
        if(treeWeight == null || treeWeight.length != def.treeWeight.length) treeWeight = def.treeWeight;
        if(tierUnlock == null || tierUnlock.length != def.tierUnlock.length) tierUnlock = def.tierUnlock;
        if(airShare == null || airShare.length != phases) airShare = def.airShare;
        if(navalShare == null || navalShare.length != phases) navalShare = def.navalShare;
        if(swarmShare == null || swarmShare.length != phases) swarmShare = def.swarmShare;
        if(swarmMin == null || swarmMin.length != phases) swarmMin = def.swarmMin;
        if(swarmTier == null || swarmTier.length != phases) swarmTier = def.swarmTier;
        if(statusChance == null || statusChance.length != def.statusChance.length) statusChance = def.statusChance;
        if(statusFrom == null || statusFrom.length != def.statusFrom.length) statusFrom = def.statusFrom;
        if(scheduleMinutes == null || scheduleSeconds == null || scheduleMinutes.length != scheduleSeconds.length){
            scheduleMinutes = def.scheduleMinutes;
            scheduleSeconds = def.scheduleSeconds;
        }
        if(disabledUnits == null) disabledUnits = new String[0];
        if(spawnRules == null) spawnRules = new SpawnRule[0];
    }

    public boolean unitDisabled(String name){
        return Structs.contains(disabledUnits, name);
    }

    public void setUnitDisabled(String name, boolean disabled){
        if(unitDisabled(name) == disabled) return;
        if(disabled){
            String[] out = new String[disabledUnits.length + 1];
            System.arraycopy(disabledUnits, 0, out, 0, disabledUnits.length);
            out[disabledUnits.length] = name;
            disabledUnits = out;
        }else{
            disabledUnits = Structs.filter(String.class, disabledUnits, s -> !s.equals(name));
        }
    }

    @Nullable SpawnRule rule(int pos){
        for(SpawnRule r : spawnRules) if(r.pos == pos) return r;
        return null;
    }

    public boolean spawnDisabled(int pos, String name){
        SpawnRule r = rule(pos);
        return r != null && Structs.contains(r.disabled, name);
    }

    public void setSpawnDisabled(int pos, String name, boolean disabled){
        if(spawnDisabled(pos, name) == disabled) return;
        SpawnRule r = rule(pos);
        if(r == null){
            r = new SpawnRule();
            r.pos = pos;
            SpawnRule[] out = new SpawnRule[spawnRules.length + 1];
            System.arraycopy(spawnRules, 0, out, 0, spawnRules.length);
            out[spawnRules.length] = r;
            spawnRules = out;
        }
        if(disabled){
            String[] out = new String[r.disabled.length + 1];
            System.arraycopy(r.disabled, 0, out, 0, r.disabled.length);
            out[r.disabled.length] = name;
            r.disabled = out;
        }else{
            r.disabled = Structs.filter(String.class, r.disabled, v -> !v.equals(name));
        }
    }

    public void clearSpawn(int pos){
        spawnRules = Structs.filter(SpawnRule.class, spawnRules, r -> r.pos != pos);
    }

    static Json json(){
        Json json = new Json();
        json.setIgnoreUnknownFields(true);
        json.setOutputType(JsonWriter.OutputType.json);
        json.setUsePrototypes(false);
        return json;
    }
}
