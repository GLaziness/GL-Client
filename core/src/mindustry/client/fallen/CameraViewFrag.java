package mindustry.client.fallen;

import arc.*;
import arc.func.*;
import arc.graphics.*;
import arc.graphics.g2d.*;
import arc.graphics.gl.*;
import arc.input.*;
import arc.math.*;
import arc.math.geom.*;
import arc.struct.*;
import arc.scene.*;
import arc.scene.event.*;
import arc.scene.ui.*;
import arc.scene.ui.layout.*;
import arc.util.*;
import mindustry.client.*;
import mindustry.game.EventType.*;
import mindustry.gen.*;
import mindustry.graphics.*;
import mindustry.ui.*;
import mindustry.ui.dialogs.*;
import mindustry.world.*;

import static arc.Core.*;
import static mindustry.Vars.*;

/**
 * Плавающее окно со второй камерой: показывает выбранную часть карты (блоки, юниты, планы).
 * ЛКМ-перетаскивание внутри - двигать вид, колесо - масштаб, уголок справа снизу - размер окна.
 * Мир рисуется в свой FrameBuffer, на время отрисовки подменяется Core.camera (по ней отсекаются блоки и юниты).
 * Режим "за пингами": вид перескакивает на последний пинг игрока (Ping Location или координаты в чате),
 * не чаще чем раз в заданную задержку - пришедшие за это время пинги заменяют друг друга, берётся последний.
 */
public class CameraViewFrag extends Table{
    private static final String P = "camview-";
    private static final Seq<CameraViewFrag> windows = new Seq<>();
    private static Group root;
    private static BaseDialog settingsDialog, pingDialog;

    private final FrameBuffer buffer = new FrameBuffer();
    private final Mat proj = new Mat(), trans = new Mat();
    private int id;
    private float viewX, viewY, zoom, viewW, viewH;
    private boolean positioned, needCenter = true, dirty = true;
    private long lastRender;
    /** Игрок, за которым следует вид; null - вид стоит на месте. */
    private @Nullable Player follow;
    /** Перескакивать на пинги игроков. */
    private boolean trackPings, hasPing;
    private float pingX, pingY;
    private long lastJump;

    private CameraViewFrag(int id){
        this.id = id;
    }

    /** Создаёт сохранённые окна. Видимость у всех общая (camview-window), остальное - своё у каждого окна. */
    public static void init(Group parent){
        root = parent;
        Events.on(WorldLoadEvent.class, e -> windows.each(w -> {
            w.needCenter = true;
            w.follow = null;
            w.hasPing = false;
        }));
        int count = settings.getInt(P + "count", 1);
        for(int i = 0; i < count; i++) create(i);
    }

    private static CameraViewFrag create(int id){
        CameraViewFrag w = new CameraViewFrag(id);
        windows.add(w);
        w.build(root);
        return w;
    }

    /** ЛКМ по кнопке панели: показать/скрыть все окна. Если окон не осталось - открывает новое. */
    public static void toggle(){
        boolean shown = !shown();
        settings.put(P + "window", shown);
        if(shown){
            if(windows.isEmpty()) addWindow(null);
            windows.each(Element::toFront);
        }
    }

    public static boolean shown(){
        return settings.getBool(P + "window", false);
    }

    /** Новое окно со сдвигом относительно from (или по центру экрана). */
    private static void addWindow(@Nullable CameraViewFrag from){
        int id = windows.size;
        if(from != null){
            settings.put(P + id + "-x", from.x + 30f);
            settings.put(P + id + "-y", from.y - 30f);
            settings.put(P + id + "-w", from.viewW);
            settings.put(P + id + "-h", from.viewH);
            settings.put(P + id + "-zoom", from.zoom);
        }else{
            settings.remove(P + id + "-x");
            settings.remove(P + id + "-y");
        }
        CameraViewFrag w = create(id);
        if(from != null){
            w.viewX = from.viewX;
            w.viewY = from.viewY;
            w.needCenter = false;
        }
        saveAll();
    }

    private void close(){
        remove();
        buffer.dispose();
        windows.remove(this);
        if(windows.isEmpty()) settings.put(P + "window", false);
        saveAll();
    }

    /** Перенумеровывает окна подряд, чтобы после закрытия среднего не оставалось дыр в ключах. */
    private static void saveAll(){
        settings.put(P + "count", windows.size);
        for(int i = 0; i < windows.size; i++){
            windows.get(i).id = i;
            windows.get(i).save();
        }
    }

    private String key(String name){
        return P + id + "-" + name;
    }

    private void save(){
        settings.put(key("x"), x);
        settings.put(key("y"), y);
        settings.put(key("w"), viewW);
        settings.put(key("h"), viewH);
        settings.put(key("zoom"), zoom);
    }

    private void build(Group parent){
        parent.addChild(this);
        viewW = settings.getFloat(key("w"), 420f);
        viewH = settings.getFloat(key("h"), 300f);
        zoom = settings.getFloat(key("zoom"), 2f);
        visible(() -> ui.hudfrag.shown && shown() && state.isGame());
        background(Styles.black6);
        margin(3f);

        table(top -> {
            top.left().defaults().size(32f).pad(1f);
            Button move = top.button(Icon.move, Styles.cleari, () -> {}).tooltip(arc.Core.bundle.get("gl.fd.cam.drag")).get();
            move.addListener(new DragListener((dx, dy) -> moveBy(dx, dy), this::save));
            top.button(Icon.zoom, Styles.cleari, () -> setView(camera.position.x, camera.position.y)).tooltip(arc.Core.bundle.get("gl.fd.cam.takemain"));
            top.button(Icon.home, Styles.cleari, this::centerOnBase).tooltip(arc.Core.bundle.get("gl.fd.cam.home"));
            top.button(Icon.players, Styles.clearTogglei, this::pickFollow).checked(b -> follow != null).tooltip(arc.Core.bundle.get("gl.fd.cam.follow"));
            top.label(() -> "x" + Strings.autoFixed(zoom, 2)).width(50f).padLeft(4f);
            top.add().growX();
            Button pings = top.button(Icon.commandRally, Styles.clearTogglei, () -> trackPings = !trackPings)
                    .checked(b -> trackPings).tooltip(arc.Core.bundle.get("gl.fd.cam.pings")).get();
            pings.addListener(new ClickListener(KeyCode.mouseRight){
                @Override
                public void clicked(InputEvent event, float x, float y){
                    showPingSettings();
                }
            });
            top.button(Icon.add, Styles.cleari, () -> addWindow(this)).tooltip(arc.Core.bundle.get("gl.fd.cam.add"));
            top.button(Icon.settings, Styles.cleari, CameraViewFrag::showSettings).tooltip("@settings");
            top.button(Icon.cancel, Styles.cleari, this::close).tooltip(arc.Core.bundle.get("gl.fd.cam.close"));
        }).growX().row();

        View view = new View();
        Image resize = new Image(Icon.resize);
        resize.addListener(new DragListener((dx, dy) -> {
            float top = y + getHeight();
            viewW = Mathf.clamp(viewW + dx, 160f, graphics.getWidth());
            viewH = Mathf.clamp(viewH - dy, 100f, graphics.getHeight());
            view.invalidateHierarchy(); //сбрасывает и кэш размеров Stack, иначе pack() возьмёт старый размер
            pack();
            setPosition(x, top - getHeight()); //верхний край окна стоит на месте
            dirty = true;
        }, this::save));
        Table corner = new Table();
        corner.touchable = Touchable.childrenOnly;
        corner.bottom();
        Label name = corner.label(() -> follow == null ? "" : follow.coloredName()).left().growX().padLeft(4f).get();
        name.touchable = Touchable.disabled;
        corner.add(resize).size(22f);

        stack(view, corner);

        update(() -> {
            if(!positioned && graphics.getWidth() > 0){
                pack();
                float sx = settings.getFloat(key("x"), graphics.getWidth() / 2f - getWidth() / 2f);
                float sy = settings.getFloat(key("y"), graphics.getHeight() / 2f - getHeight() / 2f);
                setPosition(Mathf.clamp(sx, 0, graphics.getWidth() - getWidth()), Mathf.clamp(sy, 0, graphics.getHeight() - getHeight()));
                positioned = true;
            }
        });
    }

    /** Повторное нажатие снимает слежение, иначе - список игроков. */
    private void pickFollow(){
        if(follow != null){
            follow = null;
            return;
        }
        BaseDialog dialog = new BaseDialog(arc.Core.bundle.get("gl.fd.cam.follow"));
        dialog.addCloseButton();
        dialog.cont.pane(p -> {
            p.defaults().size(320f, 44f).pad(2f);
            for(Player other : Groups.player){
                p.button(other.coloredName(), Styles.flatt, () -> {
                    follow = other;
                    dirty = true;
                    dialog.hide();
                }).row();
            }
        });
        dialog.show();
    }

    /** Пинг другого игрока (свои отсекаются при вызове): chat - координаты из чата, иначе Ping Location. Координаты мировые. */
    public static void onPing(float x, float y, boolean chat){
        if(Float.isNaN(x) || Float.isNaN(y) || !on(chat ? "ping-chat" : "ping-loc")) return;
        for(var w : windows){
            if(!w.trackPings) continue;
            w.pingX = x;
            w.pingY = y;
            w.hasPing = true;
        }
    }

    private static void showPingSettings(){
        if(pingDialog == null){
            pingDialog = new BaseDialog(arc.Core.bundle.get("gl.fd.cam.pingsettings"));
            pingDialog.addCloseButton();
            pingDialog.cont.table(t -> {
                t.defaults().left().pad(4);
                check(t, "ping-loc", arc.Core.bundle.get("gl.fd.cam.pingloc"));
                check(t, "ping-chat", arc.Core.bundle.get("gl.fd.cam.pingchat"));

                Label label = new Label("");
                Slider slider = new Slider(0, 20, 1, false);
                slider.setValue(settings.getInt(P + "ping-delay", 4));
                slider.changed(() -> {
                    settings.put(P + "ping-delay", (int)slider.getValue());
                    label.setText(arc.Core.bundle.format("gl.fd.cam.delay", Strings.autoFixed(slider.getValue() / 2f, 1)));
                });
                slider.change();
                t.add(label).row();
                t.add(slider).width(320f).row();
                t.add("[lightgray]" + arc.Core.bundle.get("gl.fd.cam.delayhint")).row();
            });
        }
        pingDialog.show();
    }

    public static void showSettings(){
        if(settingsDialog == null){
            settingsDialog = new BaseDialog(arc.Core.bundle.get("gl.fd.cam.settings"));
            settingsDialog.addCloseButton();
            settingsDialog.cont.table(t -> {
                t.defaults().left().pad(4);
                check(t, "units", arc.Core.bundle.get("gl.fd.cam.units"));
                check(t, "plans", arc.Core.bundle.get("gl.fd.cam.plans"));
                check(t, "shadows", arc.Core.bundle.get("gl.fd.cam.shadows"));
                check(t, "bullets", arc.Core.bundle.get("gl.fd.cam.bullets"));
                check(t, "effects", arc.Core.bundle.get("gl.fd.cam.effects"));

                Label label = new Label("");
                Slider slider = new Slider(5, 60, 5, false);
                slider.setValue(settings.getInt(P + "fps", 30));
                slider.changed(() -> {
                    settings.put(P + "fps", (int)slider.getValue());
                    label.setText(arc.Core.bundle.format("gl.fd.cam.fps", (int)slider.getValue()) + ((int)slider.getValue() >= 60 ? " (" + arc.Core.bundle.get("gl.fd.cam.everyframe") + ")" : ""));
                });
                slider.change();
                t.add(label).row();
                t.add(slider).width(320f).row();
                t.add("[lightgray]" + arc.Core.bundle.get("gl.fd.cam.fpshint")).row();
            });
        }
        settingsDialog.show();
    }

    private static void check(Table t, String key, String text){
        t.check(text, settings.getBool(P + key, true), b -> settings.put(P + key, b)).row();
    }

    private static boolean on(String key){
        return settings.getBool(P + key, true);
    }

    private void setView(float wx, float wy){
        viewX = Mathf.clamp(wx, 0f, world.unitWidth());
        viewY = Mathf.clamp(wy, 0f, world.unitHeight());
        dirty = true;
    }

    private void centerOnBase(){
        Building core = player.closestCore();
        if(core != null) setView(core.x, core.y);
        else setView(player.x, player.y);
    }

    /** Рисует мир вокруг (viewX, viewY) в buffer размером w x h пикселей. */
    private void renderWorld(int w, int h){
        Camera cam = camera;
        float ox = cam.position.x, oy = cam.position.y, ow = cam.width, oh = cam.height;
        boolean light = renderer.drawLight, shields = renderer.animateShields;
        var blocks = renderer.blocks;

        Draw.flush();
        proj.set(Draw.proj());
        trans.set(Draw.trans());
        buffer.resize(w, h);
        buffer.begin(Color.black);

        cam.position.set(viewX, viewY);
        cam.width = w / zoom;
        cam.height = h / zoom;
        cam.update();
        //свет копится в общей очереди и нарисовался бы в основном виде; щиты без effectBuffer рисуем упрощённо
        renderer.drawLight = false;
        renderer.animateShields = false;

        try{
            Draw.reset();
            Draw.trans().idt();
            Draw.proj(cam);
            blocks.skipRenderUpdates = true;
            blocks.processBlocks();
            Draw.sort(true);

            Draw.draw(Layer.floor, blocks.floor::drawFloor);
            if(on("shadows")) Draw.draw(Layer.block - 1, blocks::drawShadows);
            Draw.draw(Layer.block - 0.09f, () -> {
                blocks.floor.beginDraw();
                blocks.floor.drawLayer(CacheLayer.walls);
            });
            Draw.drawRange(Layer.blockBuilding, () -> Draw.shader(Shaders.blockbuild, true), Draw::shader);

            if(on("plans") && !ClientVars.hidingPlans){
                Draw.draw(Layer.plans, () -> {
                    if(renderer.showOtherBuildPlans) control.input.drawOtherBuildPlans();
                    renderer.overlays.drawFrozenPlans();
                    control.input.drawBuildPlans();
                });
            }

            blocks.drawBlocks();

            boolean units = on("units"), bullets = on("bullets"), effects = on("effects");
            Groups.draw.draw(d -> {
                if(d instanceof Unitc || d instanceof Playerc){
                    if(!units) return;
                }else if(d instanceof Bulletc){
                    if(!bullets) return;
                }else if(!effects){
                    return;
                }
                d.draw();
            });

            Draw.reset();
            Draw.flush();
        }finally{
            blocks.skipRenderUpdates = false;
            Draw.sort(false);
            buffer.end();
            cam.position.set(ox, oy);
            cam.width = ow;
            cam.height = oh;
            cam.update();
            renderer.drawLight = light;
            renderer.animateShields = shields;
            Draw.proj(proj);
            Draw.trans(trans);
            Draw.reset();
        }
    }

    private class View extends Element{
        View(){
            addListener(new InputListener(){
                float lastX, lastY;

                @Override
                public boolean touchDown(InputEvent e, float x, float y, int pointer, KeyCode button){
                    lastX = e.stageX;
                    lastY = e.stageY;
                    return true;
                }

                @Override
                public void touchDragged(InputEvent e, float x, float y, int pointer){
                    follow = null; //ручной сдвиг снимает слежение
                    setView(viewX - (e.stageX - lastX) / zoom, viewY - (e.stageY - lastY) / zoom);
                    lastX = e.stageX;
                    lastY = e.stageY;
                }

                @Override
                public boolean scrolled(InputEvent e, float x, float y, float amountX, float amountY){
                    //масштабируем относительно точки под курсором
                    float wx = viewX + (x - getWidth() / 2f) / zoom, wy = viewY + (y - getHeight() / 2f) / zoom;
                    zoom = Mathf.clamp(zoom * (amountY > 0 ? 1f / 1.15f : 1.15f), renderer.minScale(), renderer.maxScale());
                    settings.put(key("zoom"), zoom);
                    setView(wx - (x - getWidth() / 2f) / zoom, wy - (y - getHeight() / 2f) / zoom);
                    return true;
                }
            });

            //enter/exit ненадёжны: после отпускания кнопки Arc шлёт exit элементу клика, поэтому фокус держим по наведению (как в Minimap)
            update(() -> {
                Element hover = scene.getHoverElement();
                if(hover != null && hover.isDescendantOf(this)){
                    requestScroll();
                }else if(hasScroll()){
                    scene.setScrollFocus(null);
                }
            });
        }

        @Override
        public float getPrefWidth(){
            return viewW;
        }

        @Override
        public float getPrefHeight(){
            return viewH;
        }

        @Override
        public void draw(){
            int w = (int)width, h = (int)height;
            if(w <= 0 || h <= 0 || world.isGenerating()) return;

            if(follow != null){
                if(follow.isAdded()){
                    //без dirty: вид за игроком обновляется с частотой из настроек
                    viewX = follow.x;
                    viewY = follow.y;
                }else{
                    follow = null;
                }
            }

            //задержка хранится в полусекундах
            if(trackPings && hasPing && Time.timeSinceMillis(lastJump) >= settings.getInt(P + "ping-delay", 4) * 500L){
                hasPing = false;
                follow = null;
                lastJump = Time.millis();
                setView(pingX, pingY);
            }

            if(needCenter){
                needCenter = false;
                centerOnBase();
            }

            int fps = settings.getInt(P + "fps", 30);
            if(dirty || fps >= 60 || Time.timeSinceMillis(lastRender) >= 1000 / fps || buffer.getWidth() != w || buffer.getHeight() != h){
                renderWorld(w, h);
                lastRender = Time.millis();
                dirty = false;
            }

            //без смешивания: полупрозрачное (тени, планы) уменьшает альфу буфера, и окно иначе просвечивает.
            //SpriteBatch.setBlending не делает flush сам - без него режим применится ко всему накопленному UI
            Draw.flush();
            Draw.blend(Blending.disabled);
            Draw.rect(Draw.wrap(buffer.getTexture()), x + width / 2f, y + height / 2f, width, -height);
            Draw.flush();
            Draw.blend();
            Draw.color(Pal.gray, parentAlpha);
            Lines.stroke(2f);
            Lines.rect(x, y, width, height);
            Draw.reset();
        }
    }

    /** Перетаскивание с передачей смещения в координатах сцены. */
    private static class DragListener extends InputListener{
        final Floatc2 drag;
        final Runnable done;
        float lastX, lastY;

        DragListener(Floatc2 drag, Runnable done){
            this.drag = drag;
            this.done = done;
        }

        @Override
        public boolean touchDown(InputEvent e, float x, float y, int pointer, KeyCode button){
            lastX = e.stageX;
            lastY = e.stageY;
            return true;
        }

        @Override
        public void touchDragged(InputEvent e, float x, float y, int pointer){
            drag.get(e.stageX - lastX, e.stageY - lastY);
            lastX = e.stageX;
            lastY = e.stageY;
        }

        @Override
        public void touchUp(InputEvent e, float x, float y, int pointer, KeyCode button){
            done.run();
        }
    }
}
