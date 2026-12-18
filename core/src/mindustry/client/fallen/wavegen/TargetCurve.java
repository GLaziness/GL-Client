package mindustry.client.fallen.wavegen;

import arc.math.*;

/** Целевое давление (HP/мин) по времени: контрольные точки WaveGenSettings.curveMinutes, между ними интерполяция. */
public class TargetCurve{
    final float[] values;
    final boolean geometric;

    public TargetCurve(WaveGenSettings s, int mapClass){
        float mul = mapClass == 0 ? s.smallMul : mapClass == 1 ? s.mediumMul : 1f;
        values = new float[s.curve.length];
        for(int i = 0; i < values.length; i++) values[i] = Math.max(s.curve[i], 1f) * mul;
        geometric = s.geometric;
    }

    public float at(float minute){
        float[] m = WaveGenSettings.curveMinutes;
        int last = m.length - 1;
        if(minute <= m[0]) return values[0];

        int i;
        if(minute >= m[last]){
            //за последней точкой — продолжение последнего отрезка
            i = last - 1;
        }else{
            i = 0;
            while(m[i + 1] < minute) i++;
        }
        float k = (minute - m[i]) / (m[i + 1] - m[i]);
        float a = values[i], b = values[i + 1];
        if(geometric) return a * (float)Math.pow(b / a, k);
        return Math.max(Mathf.lerp(a, b, k), 1f);
    }
}
