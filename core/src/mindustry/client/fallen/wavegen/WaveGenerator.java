package mindustry.client.fallen.wavegen;

import arc.math.*;
import arc.struct.*;
import arc.util.*;
import mindustry.content.*;
import mindustry.game.*;
import mindustry.type.*;

import static mindustry.content.UnitTypes.*;

/**
 * Генератор волн под целевую кривую давления. Без UI: на вход настройки, карта и группы, которые остаются
 * (волны карты в режиме «дополнить» и заблокированные группы), на выход — новые группы.
 *
 * Схема: время делится на сегменты, в каждом — основные группы по категориям (земля/воздух/флот), «пила»
 * (группа через волну) и разведка нового тира. Каждая группа подгоняется под остаток до цели на краях сегмента
 * с учётом уже добавленных групп. Поверх — боссы и особые волны одиночными группами.
 */
public class WaveGenerator{
    public static final int ground = 0, air = 1, naval = 2;

    public static class Tree{
        public final String id;
        public final UnitType[] units;
        public final int category;
        public final boolean erekir;

        Tree(String id, int category, boolean erekir, UnitType... units){
            this.id = id;
            this.category = category;
            this.erekir = erekir;
            this.units = units;
        }
    }

    private static Tree[] trees;
    public static final String[] statusNames = {"overdrive", "overclock", "fast", "shielded"};

    /** Порядок совпадает с массивами treeEnabled/treeWeight в настройках. */
    public static Tree[] trees(){
        if(trees == null){
            trees = new Tree[]{
            new Tree("dagger", ground, false, dagger, mace, fortress, scepter, reign),
            new Tree("nova", ground, false, nova, pulsar, quasar, vela, corvus),
            new Tree("crawler", ground, false, crawler, atrax, spiroct, arkyid, toxopid),
            new Tree("flare", air, false, flare, horizon, zenith, antumbra, eclipse),
            new Tree("poly", air, false, mono, poly, mega, quad, oct),
            new Tree("risso", naval, false, risso, minke, bryde, sei, omura),
            new Tree("retusa", naval, false, retusa, oxynoe, cyerce, aegires, navanax),
            new Tree("stell", ground, true, stell, locus, precept, vanquish, conquer),
            new Tree("merui", ground, true, merui, cleroi, anthicus, tecta, collaris),
            new Tree("elude", air, true, elude, avert, obviate, quell, disrupt),
            };
        }
        return trees;
    }

    public static StatusEffect status(int i){
        return switch(i){
            case 0 -> StatusEffects.overdrive;
            case 1 -> StatusEffects.overclock;
            case 2 -> StatusEffects.fast;
            default -> StatusEffects.shielded;
        };
    }

    static final int kindBoss = 0, kindRush = 1, kindAir = 2, kindNaval = 3;

    static class Special{
        int wave, kind;
        boolean breather, escort;
    }

    final WaveGenSettings s;
    final MapAnalysis map;
    final Rand rand;
    WaveTimeline tl;
    WaveMetrics cur;
    float[] target;
    int[] capUnits;
    int dirIndex;
    /** Сколько боссов/особых волн хотели поставить и сколько влезло в лимит групп; минута последнего босса. */
    public int bossesWanted, bossesPlaced, specialsWanted, specialsPlaced;
    public float lastBoss = -1f;
    /** Точки для копий группы, которую только что вернул fit (режим «дублировать»). */
    IntSeq dup;

    public WaveGenerator(WaveGenSettings s, MapAnalysis map){
        this.s = s;
        this.map = map;
        this.rand = new Rand(s.seed);
    }

    public int mapClass(){
        return s.mapClass < 0 ? map.autoClass() : s.mapClass;
    }

    /** @param fixed группы, которые остаются как есть и учитываются в расчёте. @return только новые группы. */
    public Seq<SpawnGroup> generate(Seq<SpawnGroup> fixed){
        int budget = Math.max(4, s.maxGroups - fixed.size);
        //число сегментов оценивается заранее; если групп вышло больше лимита — повтор с меньшим числом сегментов
        //не помогло и на минимуме сегментов — урезаем бюджет особых волн (будет предупреждение)
        int cut = 0;
        Seq<SpawnGroup> out = generate(fixed, cut, 0);
        while(out.size > budget && segments > 2){
            out = generate(fixed, ++cut, 0);
        }
        for(int sc = 1; out.size > budget && sc <= budget; sc++){
            out = generate(fixed, cut, sc);
        }
        return out;
    }

    int segments;

    Seq<SpawnGroup> generate(Seq<SpawnGroup> fixed, int cut, int specialCut){
        rand.setSeed(s.seed);
        dirIndex = 0;
        segments = 0;
        dup = null;
        Seq<SpawnGroup> out = new Seq<>();
        tl = new WaveTimeline(s, map);
        int n = tl.size();
        if(n == 0 || map.spawns.isEmpty()) return out;

        TargetCurve curve = new TargetCurve(s, mapClass());
        cur = new WaveMetrics(tl, map, fixed);
        target = new float[n];
        capUnits = new int[n];
        for(int i = 0; i < n; i++){
            target[i] = curve.at(tl.minute(i)) / tl.perMinute(i);
            //живых ≈ юнитов в волне × волн за время жизни; 0.85 — запас на округление и особые волны
            capUnits[i] = Math.max(1, Math.min(s.maxUnitsWave, (int)(s.maxAlive * 0.85f * tl.gap(i) / Math.max(s.unitLifetime, 1f))));
        }

        int budget = Math.max(4, s.maxGroups - fixed.size);

        //особые волны: планируем заранее, чтобы «пила» знала, где передышки
        Seq<Special> specials = planSpecials(Math.max(0, Math.max(1, (int)(budget * 0.25f)) - specialCut));
        int specialCost = 0, breathers = 0;
        for(Special sp : specials){
            specialCost += sp.escort ? 2 : 1;
            if(sp.breather) breathers++;
        }

        boolean hasAir = anyTree(air), hasNaval = map.water && anyTree(naval) && !s.airOnly, hasGround = anyTree(ground) && !s.airOnly;
        boolean swarm = false;
        for(float v : s.swarmShare) swarm |= v > 0.01f;
        float perSegment = (hasGround ? 1 : 0) + (hasAir ? 1 : 0) + (hasNaval ? 1 : 0) + (s.saw > 0.01f ? 1 : 0) + (swarm ? 1 : 0) + 0.5f;
        int mainBudget = Math.max(3, budget - specialCost - breathers);
        segments = Mathf.clamp((int)(mainBudget / Math.max(perSegment, 1f)) - cut, 2, 40);

        //границы сегментов: поровну «стоимости» = время + изменение цели на волну (лог), чтобы там, где
        //интервал быстро меняется, сегменты были короче и линейная подгонка не промахивалась
        float[] cost = new float[n];
        for(int i = 1; i < n; i++){
            cost[i] = cost[i - 1] + (tl.minute(i) - tl.minute(i - 1)) / 30f + Math.abs((float)Math.log(target[i] / Math.max(target[i - 1], 1f))) / 0.35f;
        }
        //плюс обязательные границы в точках таблицы интервалов: там излом, цель на волну меняет направление
        IntSeq forced = new IntSeq();
        if(s.useSchedule){
            for(float m : s.scheduleMinutes){
                int w = tl.waveAt(m);
                if(w > 0 && w < n) forced.add(w);
            }
        }
        int byCost = Math.max(segments - forced.size / 2, 2);
        IntSeq starts = new IntSeq();
        starts.add(0);
        starts.addAll(forced);
        for(int k = 1, i = 1; i < n && k < byCost; i++){
            if(cost[i] >= cost[n - 1] * k / byCost){
                starts.add(i);
                k++;
            }
        }
        starts.sort();
        //убрать дубли и слишком короткие (< 2 волн) сегменты
        IntSeq clean = new IntSeq();
        for(int i = 0; i < starts.size; i++){
            int w = starts.get(i);
            if(clean.isEmpty() || w - clean.peek() >= 2) clean.add(w);
        }
        starts = clean;

        for(int k = 0; k < starts.size; k++){
            int a = starts.get(k), b = k + 1 < starts.size ? starts.get(k + 1) - 1 : n - 1;
            buildSegment(out, k, a, b, specials);
        }

        for(Special sp : specials) buildSpecial(out, sp);

        return out;
    }

    // ---------------- сегменты

    void buildSegment(Seq<SpawnGroup> out, int k, int a, int b, Seq<Special> specials){
        float tm = (tl.minute(a) + tl.minute(b)) / 2f;
        float level = 1f + rand.range(s.noise);
        int phase = Math.min((int)(tm / 30f), WaveGenSettings.phases - 1);

        float[] share = new float[3];
        if(s.airOnly){
            share[air] = 1f;
        }else{
            share[air] = anyTree(air) ? s.airShare[phase] : 0f;
            share[naval] = map.water && anyTree(naval) ? s.navalShare[phase] : 0f;
            share[ground] = anyTree(ground) ? Math.max(1f - share[air] - share[naval], 0f) : 0f;
        }
        float total = share[0] + share[1] + share[2];
        if(total <= 0f) return;
        for(int c = 0; c < 3; c++) share[c] /= total;

        int mainTier = 0;
        for(int t = 0; t < 5; t++) if(tm >= s.tierUnlock[t] + s.tierRamp) mainTier = t;
        int topTier = mainTier;
        for(int t = 0; t < 5; t++) if(tm >= s.tierUnlock[t]) topTier = Math.max(topTier, t);
        float units = Math.min(capUnits[a], capUnits[b]);
        int scoutTier = mainTier + 1 < 5 && tm >= s.tierUnlock[mainTier + 1] ? mainTier + 1 : -1;
        float scoutShare = scoutTier < 0 ? 0f : Mathf.clamp((tm - s.tierUnlock[scoutTier]) / Math.max(s.tierRamp, 1f)) * 0.5f;
        int topCat = 0;
        for(int c = 1; c < 3; c++) if(share[c] > share[topCat]) topCat = c;

        //остаток до цели на краях сегмента. Если внутри цель выгибается выше хорды (горб на изломе интервалов),
        //берётся прямая МНК по всем волнам (с весом по времени) — ошибка делится поровну, а не уходит в середину.
        //Если цель ускоряется (ниже хорды, экспонента) — края: количество × щит растут вместе, вес тоже выпуклый
        float ea = Math.max(target[a] * level - cur.weight[a], 0f), eb = Math.max(target[b] * level - cur.weight[b], 0f);
        double sw = 0, sx = 0, sy = 0, sxx = 0, sxy = 0, above = 0;
        for(int i = a; i <= b; i++){
            double wt = tl.gap(i), x = i - a, y = Math.max(target[i] * level - cur.weight[i], 0f);
            sw += wt;
            sx += wt * x;
            sy += wt * y;
            sxx += wt * x * x;
            sxy += wt * x * y;
            above += wt * (y - lerp(ea, eb, a, b, i));
        }
        float ra = ea, rb = eb;
        double den = sw * sxx - sx * sx;
        if(above > 0 && b > a && Math.abs(den) > 1e-9){
            double slope = (sw * sxy - sx * sy) / den, icept = (sy - slope * sx) / sw;
            ra = (float)Math.max(icept, 0);
            rb = (float)Math.max(icept + slope * (b - a), 0);
        }
        float saw = s.saw > 0.01f ? s.saw : 0f;

        //мелочь: младший тир, много юнитов. Забирает свою долю веса (сколько влезет в её часть лимита юнитов),
        //остальные группы делят оставшийся вес и оставшийся лимит — и добирают щитами
        float uk = 1f;
        float swShare = s.swarmShare[phase];
        int swMin = s.swarmMin[phase];
        if(swShare > 0.01f){
            int c = pickCategory(share);
            int st = Mathf.clamp(Math.min(mainTier, s.swarmTier[phase] - 1), 0, 4);
            UnitType type = pickUnit(c, st, false);
            //минимум юнитов не должен съедать весь вес волны: тир мелочи понижается, пока минимум не влезет
            float need = Math.max(Math.min(ra, rb), 1f);
            for(int t = st - 1; type != null && t >= 0 && swMin * type.health > need * 0.8f; t--){
                UnitType lower = pickUnit(c, t, false);
                if(lower != null) type = lower;
            }
            if(type != null){
                float su = Mathf.clamp(s.swarmUnits, 0.05f, 0.95f);
                float uA = type.health + shieldFor(type.health, tl.minute(a)), uB = type.health + shieldFor(type.health, tl.minute(b));
                //доля веса, но не меньше минимума юнитов; всё в пределах своей части лимита юнитов
                //и не больше 80% веса волны — минимум не должен пробивать кривую (в начале матча вес маленький)
                float wa = Math.min(Math.min(Math.max(ra * swShare, swMin * uA), capUnits[a] * su * uA), ra * 0.8f);
                float wb = Math.min(Math.min(Math.max(rb * swShare, swMin * uB), capUnits[b] * su * uB), rb * 0.8f);
                SpawnGroup g = fit(type, a, b, wa, wb, 1, su, tm, -1, true, st, false);
                if(g != null){
                    add(out, g);
                    ra = Math.max(ra - wa, 0f);
                    rb = Math.max(rb - wb, 0f);
                    uk = 1f - su;
                }
            }
        }

        for(int c = 0; c < 3; c++){
            if(share[c] < 0.02f) continue;
            float main = (1f - saw) * share[c];
            if(c == topCat && scoutTier >= 0){
                float sc = main * scoutShare;
                main -= sc;
                add(out, fit(pickUnit(c, scoutTier, true), a, b, ra * sc, rb * sc, 1, sc * uk, tm, c, false, scoutTier, saw > 0f));
            }
            add(out, fit(pickUnit(c, mainTier, topTier, Math.max(ra, rb) * main, units * main * uk), a, b, ra * main, rb * main, 1, main * uk, tm, c, c == topCat, mainTier, false));
        }

        if(saw > 0f){
            int c = pickCategory(share);
            int sp = 2;
            UnitType type = pickUnit(c, mainTier, topTier, Math.max(ra, rb) * saw * sp, units * saw * uk);
            //передышка: «пила» прерывается после тяжёлой волны
            int from = a;
            for(Special spc : specials){
                if(!spc.breather || spc.wave < a || spc.wave > b) continue;
                if(spc.wave > from) add(out, fit(type, from, spc.wave, lerp(ra, rb, a, b, from) * saw, lerp(ra, rb, a, b, spc.wave) * saw, sp, saw * uk, tm, c, false, mainTier, false));
                from = spc.wave + 1 + s.breatherWaves;
                //та же фаза, что у начала сегмента: разведчики идут на волнах между «пилой»
                if((from - a) % sp != 0) from += sp - (from - a) % sp;
            }
            if(from <= b) add(out, fit(type, from, b, lerp(ra, rb, a, b, from) * saw, rb * saw, sp, saw * uk, tm, c, false, mainTier, false));
        }
    }

    static float lerp(float ra, float rb, int a, int b, int i){
        return b > a ? Mathf.lerp(ra, rb, (float)(i - a) / (b - a)) : ra;
    }

    void add(Seq<SpawnGroup> out, SpawnGroup g){
        IntSeq copies = dup;
        dup = null;
        if(g == null) return;
        out.add(g);
        cur.add(g, 1);
        //режим «дублировать»: та же группа на остальных разрешённых точках
        if(copies != null){
            for(int i = 1; i < copies.size; i++){
                SpawnGroup c = g.copy();
                c.spawn = copies.get(i);
                out.add(c);
                cur.add(c, 1);
            }
        }
    }

    /** Точки, с которых группе можно выходить: пересечение разрешений типа и юнитов в payload. */
    IntSeq allowedSpawns(SpawnGroup g){
        IntSeq out = new IntSeq();
        for(int i = 0; i < map.spawns.size; i++){
            int p = map.spawns.get(i);
            if(s.spawnDisabled(p, g.type.name) || !map.canSpawn(g.type, p)) continue;
            if(g.payloads != null && g.payloads.contains(u -> s.spawnDisabled(p, u.name))) continue;
            out.add(p);
        }
        return out;
    }

    /** Юнит выключен совсем или не может выйти ни с одной точки (запрещён или флот без воды). */
    boolean disabled(UnitType u){
        if(s.unitDisabled(u.name)) return true;
        for(int i = 0; i < map.spawns.size; i++){
            int p = map.spawns.get(i);
            if(!s.spawnDisabled(p, u.name) && map.canSpawn(u, p)) return false;
        }
        return !map.spawns.isEmpty();
    }

    int nextSpawn(IntSeq allowed){
        return allowed.get(dirIndex++ % allowed.size);
    }

    /**
     * Подгоняет группу под нужный вес на волнах a и b (вес на волну, в среднем с учётом spacing).
     * @param unitShare доля лимита юнитов волны, которую может занять группа
     * @param solid основная группа категории: не разрежается через spacing, чтобы не было пустых волн
     * @param offPhase если группа идёт не каждую волну — ставить её на волны между «пилой» (чётный spacing со сдвигом)
     */
    SpawnGroup fit(UnitType type, int a, int b, float wa, float wb, int spacing, float unitShare, float tm, int category, boolean solid, int tier, boolean offPhase){
        if(type == null || b < a) return null;
        SpawnGroup g = new SpawnGroup(type);
        g.begin = a;
        g.end = b;
        g.effect = pickEffect(tm);
        if(s.payloadDrop && category == air && tm >= s.payloadFrom && rand.chance(s.payloadChance)) makeCarrier(g, tier);

        //точки спавна: все, одна по очереди или (режим «дублировать») копии на каждой разрешённой
        IntSeq allowed = allowedSpawns(g);
        if(allowed.isEmpty()) return null;
        IntSeq copies = null;
        g.spawn = -1;
        if(allowed.size < map.spawns.size){
            //равномерно — всегда копии на всех разрешённых точках
            if((s.spawnDuplicate || s.evenSpawns) && allowed.size > 1) copies = allowed;
            g.spawn = nextSpawn(allowed);
        }else if(!s.evenSpawns && s.directions && map.spawns.size >= 2 && rand.chance(s.directionShare)){
            g.spawn = nextSpawn(allowed);
        }

        int pts = copies != null ? copies.size : map.points(g);
        float hp = g.type.health * WaveMetrics.healthMultiplier(g) + WaveMetrics.payloadHealth(g);
        int perUnit = 1 + WaveMetrics.payloadCount(g);

        int sp = spacing;
        float ca = wa * sp / ((hp + shieldFor(hp, tl.minute(a))) * pts);
        //меньше одного юнита на точку — группа идёт с одной точки (кроме режима «равномерно»: там лучше перебор)
        if(!s.evenSpawns && ca < 0.7f && pts >= 2){
            g.spawn = nextSpawn(allowed);
            ca *= pts;
            pts = 1;
            copies = null;
        }
        //всё ещё мало — спавн реже, но всплеск (один юнит раз в sp волн) не больше ~60% порога скачка от цели волны
        if(!solid && ca < 0.5f){
            float waveTarget = Math.min(target[a], target[b]);
            if(hp * pts > waveTarget * s.maxJump * 0.6f) return null;
            int maxSp = Mathf.clamp((int)(waveTarget * s.maxJump * 0.6f / Math.max(wa, 1f)), 1, 4);
            sp = Mathf.clamp(Mathf.ceil(1f / Math.max(ca, 0.01f)), 1, maxSp);
            if(offPhase && sp > 1 && b > a){
                sp = sp <= 3 ? 2 : 4;
                g.begin = a + 1;
            }
        }
        g.spacing = sp;

        float minA = tl.minute(a), minB = tl.minute(b);
        float wA = wa * sp, wB = wb * sp;
        float countA = countAt(hp, wA, a, pts, perUnit, unitShare, minA), countB = countAt(hp, wB, b, pts, perUnit, unitShare, minB);

        int amount, max;
        if(countB >= countA){
            amount = Math.max(1, Math.round(countA));
            max = Math.max(amount, Math.round(countB));
        }else{
            //цель на волну падает (волны учащаются): количество по концу сегмента, начало добирают щиты
            amount = max = Math.max(1, Math.round(countB));
        }
        int first = g.begin, steps = (b - first) / sp, last = first + steps * sp;
        g.unitAmount = amount;
        g.max = max;
        //прибавка распределена по сегменту равномерно (а не вся на последней волне)
        g.unitScaling = max > amount && steps > 0 ? Math.max(steps / (max - amount + 1f), 0.01f) : SpawnGroup.never;

        //щиты добивают точный вес на краях (с учётом округления количества)
        float shA = shieldExact(hp, wA, amount * pts, minA), shB = shieldExact(hp, wB, g.getSpawned(last) * pts, minB);
        g.shields = shA;
        g.shieldScaling = last > first ? (shB - shA) / (last - first) : 0f;
        if(copies != null){
            //первая точка уже у самой группы, остальные — копии в add()
            g.spawn = copies.first();
            dup = copies;
        }
        return g;
    }

    /** Сколько юнитов на точку нужно для веса w при обычной доле щита, с учётом лимита юнитов. */
    float countAt(float hp, float w, int wave, int pts, int perUnit, float unitShare, float minute){
        float count = w / ((hp + shieldFor(hp, minute)) * pts);
        float cap = Math.max(1f, capUnits[wave] * Math.min(unitShare, 1f) / (pts * perUnit));
        return Math.min(count, cap);
    }

    /** Щит на юнита, чтобы n юнитов дали вес w; не больше максимальной доли и только после shieldFrom. */
    float shieldExact(float hp, float w, int n, float minute){
        if(minute < s.shieldFrom || n <= 0) return 0f;
        float maxSh = hp * s.shieldMaxHp;
        return Mathf.clamp(w / n - hp, 0f, maxSh);
    }

    float shieldFor(float hp, float minute){
        if(minute < s.shieldFrom) return 0f;
        float k = Mathf.clamp((minute - s.shieldFrom) / Math.max(180f - s.shieldFrom, 1f));
        //не выше максимального щита: иначе количество посчитается под щит, который потом обрежется
        return hp * Math.min(Math.max(Mathf.lerp(s.shieldStartHp, s.shieldEndHp, k), 0f), s.shieldMaxHp);
    }

    StatusEffect pickEffect(float tm){
        for(int i = 0; i < statusNames.length; i++){
            if(tm >= s.statusFrom[i] && s.statusChance[i] > 0f && rand.chance(s.statusChance[i])) return status(i);
        }
        return null;
    }

    /** Заменяет тип на перевозчика (mega/quad/oct) и загружает наземных юнитов младше тиром. */
    void makeCarrier(SpawnGroup g, int tier){
        UnitType carrier = tier >= 4 ? oct : tier >= 3 ? quad : tier >= 2 ? mega : null;
        if(carrier == null || disabled(carrier)) return;
        //груз — наземный юнит не старше тира волны и «Тира груза до», который влезает в перевозчик хотя бы один
        UnitType cargo = null;
        for(int t = Math.min(tier, s.payloadTier - 1); t >= 0 && cargo == null; t--){
            UnitType u = pickUnit(ground, t, false);
            if(u != null && u.allowedInPayloads && u.hitSize * u.hitSize <= carrier.payloadCapacity + 0.001f) cargo = u;
        }
        if(cargo == null) return;
        UnitType original = g.type;
        g.type = carrier;
        g.payloads = new Seq<>();
        float used = 0f, size = cargo.hitSize * cargo.hitSize;
        while(g.payloads.size < 8 && used + size <= carrier.payloadCapacity + 0.001f){
            g.payloads.add(cargo);
            used += size;
        }
        if(g.payloads.isEmpty()){
            g.payloads = null;
            g.type = original;
        }
    }

    // ---------------- выбор юнитов

    boolean treeAllowed(int i){
        Tree t = trees()[i];
        return s.treeEnabled[i] && s.treeWeight[i] > 0f && (!t.erekir || s.erekir);
    }

    boolean anyTree(int category){
        Tree[] ts = trees();
        for(int i = 0; i < ts.length; i++){
            if(ts[i].category == category && treeAllowed(i) && unitIn(ts[i], 4) != null) return true;
        }
        return false;
    }

    /** Самый старший разрешённый юнит дерева не выше тира. */
    UnitType unitIn(Tree t, int tier){
        for(int i = Math.min(tier, t.units.length - 1); i >= 0; i--){
            UnitType u = t.units[i];
            if(u != null && !disabled(u)) return u;
        }
        return null;
    }

    /**
     * Юнит тира не выше указанного, но не тяжелее веса: если один юнит на каждой точке спавна весит больше
     * maxWeight × 1.5, берётся тир ниже той же ветки. При частых волнах вес одной волны мал, и тяжёлый тир
     * пришлось бы разрежать через spacing — это даёт пустые волны и скачки.
     * И наоборот: если вес не влезает в лимит юнитов (maxUnits), берётся тир выше, но не выше уже открытого topTier.
     */
    UnitType pickUnit(int category, int tier, int topTier, float maxWeight, float maxUnits){
        UnitType picked = pickUnit(category, tier, false);
        if(picked == null) return null;
        Tree tree = Structs.find(trees(), t -> Structs.contains(t.units, picked));
        int pts = Math.max(map.spawns.size, 1);
        UnitType u = picked;
        for(int t = tier - 1; t >= 0 && u.health * pts > maxWeight * 1.5f; t--){
            UnitType lower = unitIn(tree, t);
            if(lower != null) u = lower;
        }
        for(int t = tier + 1; t <= topTier && u.health * maxUnits < maxWeight; t++){
            UnitType higher = unitIn(tree, t);
            if(higher != null) u = higher;
        }
        return u;
    }

    /** @param exact только юнит ровно этого тира (для разведки нового тира). */
    UnitType pickUnit(int category, int tier, boolean exact){
        Tree[] ts = trees();
        float sum = 0f;
        for(int i = 0; i < ts.length; i++){
            if(ts[i].category == category && treeAllowed(i) && ok(ts[i], tier, exact)) sum += s.treeWeight[i];
        }
        if(sum <= 0f) return null;
        float r = rand.random(sum);
        for(int i = 0; i < ts.length; i++){
            if(ts[i].category != category || !treeAllowed(i) || !ok(ts[i], tier, exact)) continue;
            r -= s.treeWeight[i];
            if(r <= 0f) return exact ? ts[i].units[tier] : unitIn(ts[i], tier);
        }
        return null;
    }

    boolean ok(Tree t, int tier, boolean exact){
        if(exact) return tier < t.units.length && !disabled(t.units[tier]);
        return unitIn(t, tier) != null;
    }

    int pickCategory(float[] share){
        float r = rand.random(1f);
        for(int c = 0; c < 3; c++){
            r -= share[c];
            if(r <= 0f && share[c] > 0f) return c;
        }
        for(int c = 2; c >= 0; c--) if(share[c] > 0f) return c;
        return ground;
    }

    // ---------------- особые волны

    /**
     * Бюджет групп: сначала все боссы (без эскорта), потом особые волны, эскорт — на остаток.
     * Сколько хотели и сколько поставили — в bossesWanted/Placed, specialsWanted/Placed (для предупреждения).
     */
    Seq<Special> planSpecials(int budget){
        Seq<Special> list = new Seq<>();
        int n = tl.size();
        int used = 0;
        bossesWanted = bossesPlaced = specialsWanted = specialsPlaced = 0;
        lastBoss = -1f;

        if(s.bosses && s.bossEvery > 0){
            for(float m = s.bossFrom; m < s.untilMinute; m += s.bossEvery){
                int w = tl.waveAt(m + rand.range(s.bossEvery * 0.1f));
                if(w <= 0 || w >= n) continue;
                Special sp = new Special();
                sp.wave = w;
                sp.kind = kindBoss;
                sp.breather = rand.chance(s.breatherChance);
                bossesWanted++;
                if(used < budget){
                    used++;
                    bossesPlaced++;
                    lastBoss = tl.minute(w);
                    list.add(sp);
                }
            }
        }

        IntSeq kinds = new IntSeq();
        if(s.rush) kinds.add(kindRush);
        if(s.airRaid && anyTree(air)) kinds.add(kindAir);
        if(s.navalRaid && map.water && anyTree(naval) && !s.airOnly) kinds.add(kindNaval);

        if(s.specialPerHour > 0 && !kinds.isEmpty()){
            float step = 60f / s.specialPerHour;
            for(float m = s.specialFrom; m < s.untilMinute; m += step){
                int w = tl.waveAt(m + rand.range(step * 0.4f));
                if(w <= 0 || w >= n || list.contains(o -> Math.abs(o.wave - w) <= 1)) continue;
                Special sp = new Special();
                sp.wave = w;
                sp.kind = kinds.get(rand.random(kinds.size - 1));
                sp.breather = rand.chance(s.breatherChance);
                specialsWanted++;
                if(used < budget){
                    used++;
                    specialsPlaced++;
                    list.add(sp);
                }
            }
        }

        if(s.bossEscort){
            for(Special sp : list){
                if(sp.kind == kindBoss && used < budget){
                    sp.escort = true;
                    used++;
                }
            }
        }

        list.sort(o -> o.wave);
        return list;
    }

    void buildSpecial(Seq<SpawnGroup> out, Special sp){
        int w = sp.wave;
        float tm = tl.minute(w);
        //скачок относительно предыдущей волны не больше ~90% порога предупреждения
        float prev = cur.weight[Math.max(w - 1, 0)];
        float limit = prev > 0f ? Math.max(prev * (1f + s.maxJump * 0.9f) - cur.weight[w], 0f) : Float.MAX_VALUE;

        int mainTier = 0;
        for(int t = 0; t < 5; t++) if(tm >= s.tierUnlock[t]) mainTier = t;

        if(sp.kind == kindBoss){
            float k = Mathf.clamp((tm - s.bossFrom) / Math.max(s.untilMinute - s.bossFrom, 1f));
            int tier = Mathf.clamp(Math.round(Mathf.lerp(s.bossTierMin, s.bossTierMax, k)) - 1, 0, 4);
            int c = s.airOnly ? air : pickCategory(new float[]{anyTree(ground) ? 1f : 0f, anyTree(air) ? 0.5f : 0f, map.water && anyTree(naval) ? 0.3f : 0f});
            UnitType type = pickUnit(c, tier, false);
            if(type == null) return;
            float weight = Math.min(target[w] * s.bossWeight, limit);

            SpawnGroup g = new SpawnGroup(type);
            g.begin = g.end = w;
            g.effect = StatusEffects.boss;
            IntSeq allowed = allowedSpawns(g);
            if(allowed.isEmpty()) return;
            IntSeq copies = null;
            if(s.evenSpawns){
                if(allowed.size < map.spawns.size){
                    if(allowed.size > 1) copies = allowed;
                    g.spawn = allowed.first();
                }
            }else if(allowed.size < map.spawns.size || (s.directions && map.spawns.size >= 2)){
                g.spawn = nextSpawn(allowed);
            }
            int pts = copies != null ? copies.size : map.points(g);
            float hp = type.health * WaveMetrics.healthMultiplier(g);
            //минимальный щит задаёт вес одного босса (а значит, сколько их); дальше щит добирает вес волны
            float minShield = hp * Math.max(s.bossShieldHp, 0f);
            int count = Mathf.clamp(Math.round(weight * (sp.escort ? 0.7f : 1f) / ((hp + minShield) * pts)), 1, 3);
            g.unitAmount = g.max = count;
            g.shields = Mathf.clamp(weight * (sp.escort ? 0.7f : 1f) / (count * pts) - hp, minShield, hp * Math.max(Math.max(4f, s.shieldMaxHp), s.bossShieldHp));
            dup = copies;
            add(out, g);

            if(sp.escort){
                float free = Math.min(freeShare(w), 0.5f);
                add(out, fit(pickUnit(c, Math.max(mainTier - 1, 0), mainTier, weight * 0.3f, capUnits[w] * free), w, w, weight * 0.3f, weight * 0.3f, 1, free, tm, c, true, mainTier, false));
            }
            return;
        }

        float weight = Math.min(target[w] * s.specialWeight, limit);
        UnitType type;
        int c;
        if(sp.kind == kindRush){
            c = s.airOnly ? air : rand.chance(0.6) ? ground : air;
            type = c == air ? pickFrom(flare, horizon) : pickFrom(crawler, dagger, atrax);
            if(type == null){
                c = air;
                type = pickFrom(flare, horizon);
            }
        }else{
            c = sp.kind == kindAir ? air : naval;
            type = pickUnit(c, mainTier, mainTier, weight, capUnits[w]);
        }
        if(type == null) return;
        //только то, что осталось от лимита юнитов этой волны: остальные группы уже идут в ней
        add(out, fit(type, w, w, weight, weight, 1, freeShare(w), tm, c, true, mainTier, false));
    }

    /** Доля лимита юнитов волны, ещё не занятая уже добавленными группами. */
    float freeShare(int wave){
        return Mathf.clamp((capUnits[wave] - cur.units[wave]) / (float)capUnits[wave], 0.02f, 1f);
    }

    /** Случайный разрешённый юнит из списка. */
    UnitType pickFrom(UnitType... types){
        Seq<UnitType> ok = Seq.with(types).select(t -> !disabled(t));
        return ok.isEmpty() ? null : ok.get(rand.random(ok.size - 1));
    }
}
