package mindustry.client.fallen.wavegen;

import arc.struct.*;
import mindustry.game.*;

/** Сводка по результату: таблица контрольных точек и предупреждения (ключи бандла + аргументы). */
public class WaveReport{
    public static class Warning{
        public final String key;
        public final Object[] args;

        public Warning(String key, Object... args){
            this.key = key;
            this.args = args;
        }
    }

    public final WaveTimeline timeline;
    public final TargetCurve curve;
    public final WaveMetrics result, original;
    public final Seq<WaveMetrics.Point> points = new Seq<>();
    public final Seq<Warning> warnings = new Seq<>();
    public int maxAlive;

    public WaveReport(WaveGenSettings s, MapAnalysis map, int mapClass, Seq<SpawnGroup> groups, Seq<SpawnGroup> mapGroups){
        timeline = new WaveTimeline(s, map);
        curve = new TargetCurve(s, mapClass);
        result = new WaveMetrics(timeline, map, groups);
        original = new WaveMetrics(timeline, map, mapGroups);

        for(float m = 30; m <= Math.max(s.untilMinute, 30); m += 30){
            points.add(result.point(m, curve, s.unitLifetime));
        }

        if(map.spawns.isEmpty()) warnings.add(new Warning("wavegen.warn.nospawns"));
        if(!map.waveTimer) warnings.add(new Warning("wavegen.warn.notimer"));
        if(map.waitEnemies) warnings.add(new Warning("wavegen.warn.wait"));
        if(groups.size > s.maxGroups) warnings.add(new Warning("wavegen.warn.groups", groups.size, s.maxGroups));

        int n = result.size();
        int empty = 0, firstEmpty = -1, jumps = 0, firstJump = -1, over = 0, firstOver = -1, maxUnits = 0;
        for(int i = 0; i < n; i++){
            float w = result.weight[i];
            if(w <= 0f){
                empty++;
                if(firstEmpty < 0) firstEmpty = i + 1;
            }
            if(i > 0 && result.weight[i - 1] > 0f && w > result.weight[i - 1] * (1f + s.maxJump)){
                jumps++;
                if(firstJump < 0) firstJump = i + 1;
            }
            if(result.units[i] > s.maxUnitsWave){
                over++;
                if(firstOver < 0) firstOver = i + 1;
            }
            maxUnits = Math.max(maxUnits, result.units[i]);
            maxAlive = Math.max(maxAlive, result.alive(i, s.unitLifetime));
        }

        if(empty > 0) warnings.add(new Warning("wavegen.warn.empty", empty, firstEmpty));
        if(jumps > 0) warnings.add(new Warning("wavegen.warn.jump", jumps, firstJump, (int)(s.maxJump * 100)));
        if(over > 0) warnings.add(new Warning("wavegen.warn.units", over, firstOver, maxUnits, s.maxUnitsWave));
        if(maxAlive > s.maxAlive) warnings.add(new Warning("wavegen.warn.alive", maxAlive, s.maxAlive));

        for(WaveMetrics.Point p : points){
            if(p.wave > 0 && Math.abs(p.deviation) > s.deviationWarn){
                warnings.add(new Warning("wavegen.warn.deviation", time(p.minute), (p.deviation > 0 ? "+" : "") + Math.round(p.deviation * 100)));
            }
        }
    }

    /** Минуты в формате ч:мм. */
    public static String time(float minute){
        int m = Math.round(minute);
        return m / 60 + ":" + (m % 60 < 10 ? "0" : "") + m % 60;
    }
}
