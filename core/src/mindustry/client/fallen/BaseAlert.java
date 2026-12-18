package mindustry.client.fallen;

import arc.*;
import arc.graphics.*;
import arc.graphics.g2d.*;
import arc.math.*;
import arc.struct.*;
import arc.scene.ui.*;
import arc.scene.ui.layout.*;
import arc.util.*;
import mindustry.game.EventType.*;
import mindustry.gen.*;
import mindustry.graphics.*;
import mindustry.input.DesktopInput;
import mindustry.ui.*;
import mindustry.ui.dialogs.*;
import mindustry.world.blocks.ConstructBlock.*;
import mindustry.world.blocks.defense.MendProjector;
import mindustry.world.blocks.defense.MendProjector.*;
import mindustry.world.blocks.defense.RegenProjector;
import mindustry.world.blocks.defense.RegenProjector.*;
import mindustry.world.meta.*;

import static arc.Core.*;
import static mindustry.Vars.*;

/**
 * Предупреждение о повреждении базы.
 *
 * - урон по постройке в радиусе работающей хилки (мендер/мендпроектор/регенпроектор) игнорируется;
 * - урон вне хилок - оранжевый знак, разрушение постройки - красный;
 * - один знак на зону N тайлов: новые попадания рядом сливаются в него и продлевают жизнь знака;
 * - вокруг юнита (или центра камеры в свободной камере) круг цвета худшей тревоги и линии до знаков.
 * Расстояние, длительность, цвета и вид настраиваются в {@link #showSettings()} (ПКМ по кнопке на панели).
 *
 * Урон определяется сравнением здоровья построек между проходами, поэтому работает и в одиночной игре, и на сервере.
 */
public class BaseAlert{
    private static final float scanInterval = 10f;
    private static final String P = "basealert-";
    /** Вид: линия и круг, только линия, только круг, только значки. */
    private static final String[] modes = {"gl.fd.basealert.mode.0", "gl.fd.basealert.mode.1", "gl.fd.basealert.mode.2", "gl.fd.basealert.mode.3"};
    private static final Color damageColor = new Color(), destroyColor = new Color();
    private static BaseDialog settingsDialog;

    private static final Seq<Alert> alerts = new Seq<>();
    private static final Seq<Building> healers = new Seq<>();
    private static IntFloatMap lastHealth = new IntFloatMap(), nextHealth = new IntFloatMap();
    private static float scanTimer;

    private static class Alert{
        float x, y, time;
        int hits;
        boolean destroyed;
    }

    static{
        Events.on(WorldLoadEvent.class, e -> reset());

        Events.on(BlockDestroyEvent.class, e -> {
            if(!enabled() || e.tile.build == null || e.tile.build.team != player.team()) return;
            hit(e.tile.build.x, e.tile.build.y, true);
        });
    }

    public static boolean enabled(){
        return settings.getBool("basealert", false);
    }

    private static float lifetime(){
        return settings.getInt(P + "lifetime", 5) * 60f;
    }

    private static float clusterRange(){
        return settings.getInt(P + "range", 10) * tilesize;
    }

    private static int mode(){
        return settings.getInt(P + "mode", 0);
    }

    public static void showSettings(){
        if(settingsDialog == null){
            settingsDialog = new BaseDialog(arc.Core.bundle.get("gl.fd.basealert.settings"));
            settingsDialog.addCloseButton();
            settingsDialog.cont.table(t -> {
                t.defaults().left().pad(4);
                slider(t, "range", 10, 2, 40, v -> arc.Core.bundle.format("gl.fd.basealert.range", v));
                slider(t, "lifetime", 5, 1, 30, v -> arc.Core.bundle.format("gl.fd.basealert.lifetime", v));

                t.add(arc.Core.bundle.get("gl.fd.basealert.view")).row();
                t.table(m -> {
                    m.defaults().size(160f, 40f).pad(2f);
                    for(int i = 0; i < modes.length; i++){
                        int mode = i;
                        m.button(arc.Core.bundle.get(modes[i]), Styles.flatTogglet, () -> settings.put(P + "mode", mode))
                                .checked(b -> mode() == mode);
                        if(i % 2 == 1) m.row();
                    }
                }).row();

                colorButton(t, "damage", Color.orange, arc.Core.bundle.get("gl.fd.basealert.color.damage"));
                colorButton(t, "destroy", Color.scarlet, arc.Core.bundle.get("gl.fd.basealert.color.destroy"));
            });
        }
        settingsDialog.show();
    }

    private static void slider(Table t, String key, int def, int min, int max, arc.func.Func<Integer, String> text){
        Label label = new Label("");
        Slider slider = new Slider(min, max, 1, false);
        slider.setValue(settings.getInt(P + key, def));
        slider.changed(() -> {
            settings.put(P + key, (int)slider.getValue());
            label.setText(text.get((int)slider.getValue()));
        });
        slider.change();
        t.add(label).row();
        t.add(slider).width(320f).row();
    }

    private static void colorButton(Table t, String key, Color def, String text){
        t.table(row -> {
            row.left();
            row.button(b -> b.image(Tex.whiteui).size(28f).update(i -> i.setColor(alertColor(key, def))), Styles.squarei, () ->
                    ui.picker.show(alertColor(key, def).cpy(), false, c -> settings.put(P + key + "-color", c.rgba8888()))
            ).size(40f);
            row.add(text).padLeft(8f);
            row.button(Icon.refreshSmall, Styles.clearNonei, () -> settings.remove(P + key + "-color")).size(32f).padLeft(8f).tooltip("@settings.resetKey");
        }).row();
    }

    private static Color alertColor(String key, Color def){
        Color out = key.equals("damage") ? damageColor : destroyColor;
        return out.set(settings.getInt(P + key + "-color", def.rgba8888()));
    }

    private static void reset(){
        alerts.clear();
        lastHealth.clear();
        nextHealth.clear();
    }

    public static void update(){
        if(!enabled()){
            if(lastHealth.size > 0 || alerts.any()) reset();
            return;
        }

        float lifetime = lifetime();
        alerts.remove(a -> Time.time - a.time > lifetime);

        if((scanTimer += Time.delta) < scanInterval) return;
        scanTimer = 0f;

        var team = player.team();
        healers.clear();
        for(var h : indexer.getFlagged(team, BlockFlag.blockRepair)){
            if(h.efficiency > 0f && !h.isHealSuppressed()) healers.add(h);
        }

        nextHealth.clear();
        for(var b : team.data().buildings){
            if(b instanceof ConstructBuild) continue;
            float prev = lastHealth.get(b.id, -1f);
            if(prev >= 0f && b.health < prev - 0.001f && !covered(b)){
                hit(b.x, b.y, false);
            }
            nextHealth.put(b.id, b.health);
        }

        var tmp = lastHealth;
        lastHealth = nextHealth;
        nextHealth = tmp;
    }

    /** Постройка в радиусе работающей хилки (и сама не под подавлением лечения). */
    private static boolean covered(Building b){
        if(b.isHealSuppressed()) return false;
        float half = b.hitSize() / 2f;
        for(var h : healers){
            if(h instanceof MendBuild m && m.block instanceof MendProjector mp){
                if(b.within(m, mp.range + m.phaseHeat * mp.phaseRangeBoost + half)) return true;
            }else if(h instanceof RegenProjectorBuild r && r.block instanceof RegenProjector rp){
                float reach = rp.range * tilesize / 2f + half;
                if(Math.abs(b.x - r.x) < reach && Math.abs(b.y - r.y) < reach) return true;
            }
        }
        return false;
    }

    private static void hit(float x, float y, boolean destroyed){
        float clusterRange = clusterRange();
        Alert alert = alerts.find(a -> Mathf.within(a.x, a.y, x, y, clusterRange));
        if(alert == null){
            alert = new Alert();
            alert.x = x;
            alert.y = y;
            alerts.add(alert);
        }else{
            // Знак ползёт к центру скопления попаданий
            alert.hits = Math.min(alert.hits + 1, 20);
            alert.x += (x - alert.x) / (alert.hits + 1);
            alert.y += (y - alert.y) / (alert.hits + 1);
        }
        alert.time = Time.time;
        alert.destroyed |= destroyed;
    }

    public static void draw(){
        if(!enabled() || alerts.isEmpty()) return;

        float cx = camera.position.x, cy = camera.position.y;
        boolean freeCam = player.dead() || (control.input instanceof DesktopInput d && d.panning);
        if(!freeCam){
            cx = player.unit().x;
            cy = player.unit().y;
        }

        // При отдалении камеры знаки и линии не должны превращаться в точки
        float scale = Math.max(1f, 4f / renderer.getDisplayScale());
        float radius = (freeCam ? 24f : Math.max(player.unit().hitSize, 8f) + 16f) * scale;
        float iconSize = 14f * scale;
        float pulse = Mathf.absin(Time.time, 6f, 1f);
        float lifetime = lifetime();
        int mode = mode();
        boolean lines = mode == 0 || mode == 1, circle = mode == 0 || mode == 2;
        // Без круга линии начинаются от самого юнита/центра камеры
        float lineStart = circle ? radius : 0f;

        Draw.z(Layer.overlayUI);

        if(circle){
            boolean anyDestroyed = alerts.contains(a -> a.destroyed);
            Lines.stroke(2f * scale, color(anyDestroyed, 0.6f + pulse * 0.4f));
            Lines.circle(cx, cy, radius);
        }

        for(var a : alerts){
            float alpha = Mathf.clamp((lifetime - (Time.time - a.time)) / 60f);
            float dst = Mathf.dst(cx, cy, a.x, a.y);

            if(lines && dst > lineStart + iconSize){
                float angle = Angles.angle(cx, cy, a.x, a.y);
                Lines.stroke(1.5f * scale, color(a.destroyed, 0.7f * alpha));
                Lines.line(cx + Angles.trnsx(angle, lineStart), cy + Angles.trnsy(angle, lineStart),
                        a.x - Angles.trnsx(angle, iconSize * 0.6f), a.y - Angles.trnsy(angle, iconSize * 0.6f));
            }

            Draw.color(color(a.destroyed, alpha));
            float size = iconSize * (1f + pulse * 0.15f);
            Draw.rect(Icon.warning.getRegion(), a.x, a.y, size, size);
        }

        Draw.reset();
    }

    private static Color color(boolean destroyed, float alpha){
        return Tmp.c1.set(destroyed ? alertColor("destroy", Color.scarlet) : alertColor("damage", Color.orange)).a(alpha);
    }
}
