package mindustry.client.fallen.wavegen;

import arc.*;
import arc.graphics.*;
import arc.graphics.g2d.*;
import arc.math.*;
import arc.math.geom.*;
import arc.scene.*;
import arc.scene.event.*;
import arc.scene.ui.layout.*;
import arc.util.*;
import arc.util.pooling.*;
import mindustry.gen.*;
import mindustry.graphics.*;
import mindustry.ui.*;

/** График давления по времени, логарифмическая шкала: цель, результат (волны и среднее за 5 мин), волны карты. */
public class PressureGraph extends Element{
    static final float step = 0.5f, window = 5f;
    static final Color targetColor = Pal.accent, resultColor = Pal.heal, mapColor = Color.gray, waveColor = Pal.heal.cpy().a(0.25f);

    WaveReport report;
    float until = 210;
    float[] target, result, original;
    float minV = 1000, maxV = 1e7f;

    public PressureGraph(){
        touchable = Touchable.enabled;
    }

    public void set(WaveReport report, float until){
        this.report = report;
        this.until = Math.max(until, 30);
        int n = (int)(this.until / step) + 1;
        target = new float[n];
        result = new float[n];
        original = new float[n];
        float lo = Float.MAX_VALUE, hi = 1f;
        for(int i = 0; i < n; i++){
            float m = i * step;
            target[i] = report.curve.at(m);
            result[i] = report.result.windowPressure(m, window);
            original[i] = report.original.windowPressure(m, window);
            lo = Math.min(lo, target[i]);
            hi = Math.max(hi, Math.max(target[i], Math.max(result[i], original[i])));
        }
        for(int i = 0; i < report.result.size(); i++) hi = Math.max(hi, report.result.pressure(i));
        minV = Mathf.pow(10, Mathf.floor(Mathf.log(10, Math.max(lo / 2f, 10f))));
        maxV = Mathf.pow(10, Mathf.ceil(Mathf.log(10, hi * 1.2f)));
    }

    float ly(float v, float gy, float gh){
        if(v <= minV) return gy;
        return gy + Mathf.clamp((Mathf.log(10, v) - Mathf.log(10, minV)) / (Mathf.log(10, maxV) - Mathf.log(10, minV))) * gh;
    }

    @Override
    public void draw(){
        Draw.color(Color.white, parentAlpha);
        Tex.pane.draw(x, y, width, height);
        if(report == null) return;

        Font font = Fonts.outline;
        GlyphLayout lay = Pools.obtain(GlyphLayout.class, GlyphLayout::new);
        font.getData().setScale(0.8f);
        lay.setText(font, "10M");
        float padL = lay.width + Scl.scl(10f), padB = lay.height + Scl.scl(12f), padT = lay.height + Scl.scl(10f), padR = lay.width;
        float gx = x + padL, gy = y + padB, gw = width - padL - padR, gh = height - padB - padT;

        //сетка по декадам
        for(float v = minV; v <= maxV * 1.01f; v *= 10f){
            float cy = ly(v, gy, gh);
            Draw.color(Color.lightGray, 0.15f * parentAlpha);
            Lines.stroke(Scl.scl(1f));
            Lines.line(gx, cy, gx + gw, cy);
            font.setColor(Color.lightGray);
            font.draw(WaveGenDialog.num(v), x + Scl.scl(4f), cy + lay.height / 2f);
        }

        //фазы
        for(int i = 0; i * 30 <= until; i++){
            float cx = gx + i * 30 / until * gw;
            Draw.color(Color.lightGray, 0.25f * parentAlpha);
            Lines.line(cx, gy, cx, gy + gh);
            font.setColor(Color.lightGray);
            font.draw(WaveReport.time(i * 30), cx, gy - Scl.scl(4f), Align.center);
            if(i * 30 < until && Core.bundle.has("wavegen.phase." + i)){
                font.setColor(Pal.lightishGray);
                font.draw(Core.bundle.get("wavegen.phase." + i), cx + Math.min(30 / until * gw, gx + gw - cx) / 2f, y + height - Scl.scl(4f), Align.center);
            }
        }

        if(!clipBegin(gx, gy, gw, gh + Scl.scl(1f))){
            Pools.free(lay);
            font.getData().setScale(1f);
            return;
        }

        //отдельные волны
        WaveMetrics res = report.result;
        Draw.color(waveColor, waveColor.a * parentAlpha);
        Lines.stroke(Scl.scl(1f));
        float px = 0, py = 0;
        for(int i = 0; i < res.size(); i++){
            float cx = gx + res.timeline.minute(i) / until * gw, cy = ly(res.pressure(i), gy, gh);
            if(i > 0) Lines.line(px, py, cx, cy);
            px = cx;
            py = cy;
        }

        line(original, mapColor, Scl.scl(2f), gx, gy, gw, gh);
        line(target, targetColor, Scl.scl(2.5f), gx, gy, gw, gh);
        line(result, resultColor, Scl.scl(3f), gx, gy, gw, gh);

        //наведение
        Vec2 mouse = stageToLocalCoordinates(Core.input.mouse());
        float mx = x + mouse.x;
        if(mouse.x >= padL && mouse.x <= padL + gw && mouse.y >= 0 && mouse.y <= height){
            float minute = (mx - gx) / gw * until;
            int idx = Mathf.clamp(Math.round(minute / step), 0, target.length - 1);
            Draw.color(Color.white, 0.4f * parentAlpha);
            Lines.line(mx, gy, mx, gy + gh);
            int wave = report.timeline.waveAt(minute);
            String text = WaveReport.time(minute) + (wave < report.timeline.size() ? "  #" + (wave + 1) : "") +
                "\n[#" + targetColor + "]" + Core.bundle.get("wavegen.graph.target") + ": " + WaveGenDialog.num(target[idx]) +
                "\n[#" + resultColor + "]" + Core.bundle.get("wavegen.graph.result") + ": " + WaveGenDialog.num(result[idx]) +
                "\n[#" + mapColor + "]" + Core.bundle.get("wavegen.graph.map") + ": " + WaveGenDialog.num(original[idx]);
            font.setColor(Color.white);
            boolean right = mx < gx + gw / 2f;
            font.draw(text, right ? mx + Scl.scl(6f) : mx - Scl.scl(6f), gy + gh - Scl.scl(6f), right ? Align.left : Align.right);
        }

        clipEnd();
        Draw.reset();
        font.setColor(Color.white);
        font.getData().setScale(1f);
        Pools.free(lay);
    }

    void line(float[] values, Color color, float stroke, float gx, float gy, float gw, float gh){
        Draw.color(color, parentAlpha);
        Lines.stroke(stroke);
        for(int i = 1; i < values.length; i++){
            float x0 = gx + (i - 1) * step / until * gw, x1 = gx + i * step / until * gw;
            if(values[i - 1] <= 0f && values[i] <= 0f) continue;
            Lines.line(x0, ly(values[i - 1], gy, gh), x1, ly(values[i], gy, gh));
        }
    }
}
