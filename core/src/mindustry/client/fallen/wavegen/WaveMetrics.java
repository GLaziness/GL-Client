package mindustry.client.fallen.wavegen;

import arc.struct.*;
import mindustry.game.*;
import mindustry.type.*;

/**
 * Вес, юниты и давление по волнам. Всё считается через SpawnGroup.getSpawned/getShield, как в WaveSpawner:
 * вес группы = (health × healthMultiplier статуса + щит + health юнитов в payload) × количество × точек.
 */
public class WaveMetrics{
    public final WaveTimeline timeline;
    public final MapAnalysis map;
    /** По волнам, индекс = номер волны − 1. */
    public final float[] weight;
    public final int[] units;
    /** Засчитывать юнитов в payload (только если на карте процессор выгрузки — сами волны груз не выгружают). */
    public final boolean payloads;

    public WaveMetrics(WaveTimeline timeline, MapAnalysis map){
        this.timeline = timeline;
        this.map = map;
        payloads = timeline.s.payloadDrop;
        weight = new float[timeline.size()];
        units = new int[timeline.size()];
    }

    public WaveMetrics(WaveTimeline timeline, MapAnalysis map, Seq<SpawnGroup> groups){
        this(timeline, map);
        for(SpawnGroup g : groups) add(g, 1);
    }

    /** Добавляет (sign = 1) или вычитает (sign = -1) вклад группы. */
    public void add(SpawnGroup g, int sign){
        int points = map.points(g);
        if(points == 0 || g.type == null) return;
        int from = Math.max(g.begin, 0), to = Math.min(g.end, weight.length - 1);
        for(int i = from; i <= to; i++){
            int count = g.getSpawned(i);
            if(count <= 0) continue;
            weight[i] += sign * (unitWeight(g, i) + (payloads ? payloadHealth(g) : 0f)) * count * points;
            units[i] += sign * count * points * (1 + (payloads ? payloadCount(g) : 0));
        }
    }

    public static float healthMultiplier(SpawnGroup g){
        //invincible и подобные дают бесконечность, на графике это бессмысленно
        return g.effect == null ? 1f : Math.min(g.effect.healthMultiplier, 100f);
    }

    /** Вес одного юнита группы на волне (индекс), без груза. */
    public static float unitWeight(SpawnGroup g, int wave){
        return g.type.health * healthMultiplier(g) + g.getShield(wave);
    }

    public static float payloadHealth(SpawnGroup g){
        float sum = 0f;
        if(g.payloads != null){
            for(UnitType t : g.payloads) if(t != null) sum += t.health;
        }
        return sum;
    }

    public static int payloadCount(SpawnGroup g){
        int c = 0;
        if(g.payloads != null){
            for(UnitType t : g.payloads) if(t != null) c++;
        }
        return c;
    }

    public int size(){
        return weight.length;
    }

    /** Давление волны: вес × волн в минуту. */
    public float pressure(int wave){
        return weight[wave] * timeline.perMinute(wave);
    }

    /** Среднее давление в окне вокруг минуты: сумма весов волн в окне / длина окна. */
    public float windowPressure(float minute, float window){
        float from = (minute - window / 2f) * 60f, to = (minute + window / 2f) * 60f;
        float sum = 0f;
        FloatSeq t = timeline.times;
        for(int i = 0; i < t.size; i++){
            float v = t.get(i);
            if(v >= from && v < to) sum += weight[i];
        }
        return sum / window;
    }

    /** Оценка живых юнитов одновременно на волне: сумма юнитов волн за последние lifetime секунд. */
    public int alive(int wave, float lifetime){
        FloatSeq t = timeline.times;
        float from = t.get(wave) - lifetime;
        int sum = 0;
        for(int i = wave; i >= 0 && t.get(i) > from; i--) sum += units[i];
        return sum;
    }

    /** Строка таблицы по контрольной точке. */
    public static class Point{
        public float minute;
        /** Номер волны (отображаемый), 0 — волн нет. */
        public int wave;
        public float weight, pressure, target, deviation;
        public int units, alive;
    }

    /** Окно усреднения: 5 минут, но не меньше 4 волн (чётное — «пила» через волну не искажает среднее). */
    public Point point(float minute, TargetCurve curve, float lifetime){
        Point p = new Point();
        p.minute = minute;
        p.target = curve.at(minute);
        int w = timeline.waveAt(minute);
        if(w >= size()) return p;
        p.wave = w + 1;
        float window = Math.max(5f, timeline.gap(w) * 4f / 60f);
        p.pressure = windowPressure(minute, window);
        p.deviation = p.target > 0 ? p.pressure / p.target - 1f : 0f;

        float from = (minute - window / 2f) * 60f, to = (minute + window / 2f) * 60f;
        float wsum = 0f;
        int usum = 0, n = 0;
        for(int i = 0; i < size(); i++){
            float v = timeline.times.get(i);
            if(v >= from && v < to){
                wsum += weight[i];
                usum += units[i];
                p.alive = Math.max(p.alive, alive(i, lifetime));
                n++;
            }
        }
        if(n > 0){
            p.weight = wsum / n;
            p.units = Math.round((float)usum / n);
        }
        return p;
    }
}
