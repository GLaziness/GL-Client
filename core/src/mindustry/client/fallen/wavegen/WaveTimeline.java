package mindustry.client.fallen.wavegen;

import arc.math.*;
import arc.struct.*;

/**
 * Время прихода волн. Индекс i — волна с номером i+1 (тот, что передаётся в SpawnGroup.getSpawned).
 * Интервал берётся из таблицы «минута -> секунды», не больше базового. Отсчёт идёт посекундно: при уменьшении
 * интервала оставшееся время урезается до нового интервала.
 */
public class WaveTimeline{
    static final int maxWaves = 20000;

    /** Время прихода волны, секунды от старта карты. */
    public final FloatSeq times = new FloatSeq();
    public final float base;
    final WaveGenSettings s;

    public WaveTimeline(WaveGenSettings s, MapAnalysis map){
        this.s = s;
        base = Math.max(1f, s.baseSpacing > 0 ? s.baseSpacing : map.waveSpacing);

        float until = s.untilMinute * 60f;
        float t = map.initialWaveSpacing <= 0 ? base * 2f : map.initialWaveSpacing;
        while(t <= until && times.size < maxWaves){
            times.add(t);
            float cd = interval(t);
            while(cd > 0){
                t += 1f;
                cd = Math.min(cd - 1f, interval(t));
            }
        }
    }

    /** Интервал волн в момент времени, секунды. */
    public float interval(float sec){
        if(!s.useSchedule || s.scheduleMinutes.length == 0) return base;
        float m = sec / 60f;
        float[] mins = s.scheduleMinutes, secs = s.scheduleSeconds;
        float v;
        if(m <= mins[0]){
            v = base;
        }else if(m >= mins[mins.length - 1]){
            v = val(secs[secs.length - 1]);
        }else{
            int i = 0;
            while(i < mins.length - 2 && m > mins[i + 1]) i++;
            float k = (m - mins[i]) / Math.max(mins[i + 1] - mins[i], 0.0001f);
            v = Mathf.lerp(val(secs[i]), val(secs[i + 1]), Mathf.clamp(k));
        }
        return Math.max(1f, Mathf.ceil(Math.min(v, base)));
    }

    float val(float v){
        return v < 0 ? base : v;
    }

    public int size(){
        return times.size;
    }

    public float minute(int wave){
        return times.get(wave) / 60f;
    }

    /** Интервал до следующей волны (у последней — текущий интервал), секунды. */
    public float gap(int wave){
        if(wave + 1 < times.size) return times.get(wave + 1) - times.get(wave);
        return interval(times.get(wave));
    }

    /** Волн в минуту в районе волны. */
    public float perMinute(int wave){
        return 60f / Math.max(gap(wave), 1f);
    }

    /** Первая волна, пришедшая не раньше указанной минуты (или size()). */
    public int waveAt(float minute){
        float sec = minute * 60f;
        for(int i = 0; i < times.size; i++){
            if(times.get(i) >= sec) return i;
        }
        return times.size;
    }
}
