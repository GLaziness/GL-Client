package mindustry.client.fallen;

import arc.*;
import arc.files.*;
import arc.input.*;
import arc.math.*;
import arc.scene.*;
import arc.scene.event.*;
import arc.scene.ui.layout.*;
import arc.struct.*;
import arc.util.*;
import mindustry.game.*;
import mindustry.gen.*;
import mindustry.graphics.*;
import mindustry.ui.*;
import mindustry.ui.dialogs.*;

import static mindustry.Vars.*;

/**
 * Пресеты террейна для режима "Edit In-Game" (жилы руды + вода и т.п.).
 * Сохранение: Alt + выделение схемы (копирует пол/руду), затем "Save" в окне.
 * Хранятся отдельно от обычных схем: dataDirectory/terrain-presets/*.msch
 */
public class TerrainPresetsFrag extends Table {
    private final Fi dir = dataDirectory.child("terrain-presets");
    private final Seq<Schematic> presets = new Seq<>();
    private final Table list = new Table();
    private boolean collapsed = Core.settings.getBool("tp-collapsed", false);
    private boolean positioned = false;
    private float lastX, lastY;

    public void build(Group parent){
        parent.addChild(this);
        load();

        visible(() -> ui.hudfrag.shown && state.isGame() && state.rules.editor);
        background(Styles.black6);
        margin(4f);

        table(top -> {
            top.add("Terrain presets").color(Pal.accent).growX().left().padRight(6f);
            top.button(Icon.save, Styles.cleari, this::saveFromSelection).size(36f)
                .disabled(b -> control.input.lastSchematic == null)
                .tooltip("Save last selection (Alt + schematic select copies terrain)");
            top.button(Icon.pick, Styles.cleari, () -> ui.oreGenFrag.toggle()).size(36f)
                .tooltip(Core.bundle.get("fdgen.ores.title"));
            top.button(Icon.resize, Styles.cleari, () -> {
                collapsed = !collapsed;
                Core.settings.put("tp-collapsed", collapsed);
                rebuild();
            }).size(36f);
            addDrag(top.button(Icon.move, Styles.cleari, () -> {}).size(36f).get());
        }).growX().row();

        add(list).growX();

        update(() -> {
            if(!positioned && Core.graphics.getWidth() > 0){
                //позиция - по верхнему левому углу: при разворачивании список растёт вниз, заголовок остаётся на месте
                //старое сохранение - по нижнему краю ("tp-y")
                float top = Core.settings.has("tp-top") ? Core.settings.getFloat("tp-top") :
                    Core.settings.getFloat("tp-y", Core.graphics.getHeight() / 2f) + height;
                setPosition(
                    Mathf.clamp(Core.settings.getFloat("tp-x", 10f), 0, Core.graphics.getWidth() - width),
                    Mathf.clamp(top - height, 0, Core.graphics.getHeight() - height));
                positioned = true;
            }
        });

        rebuild();
    }

    private void addDrag(Element drag){
        drag.addListener(new InputListener(){
            @Override public boolean touchDown(InputEvent e, float x, float y, int p, KeyCode b){
                lastX = e.stageX; lastY = e.stageY;
                return true;
            }
            @Override public void touchDragged(InputEvent e, float x, float y, int p){
                moveBy(e.stageX - lastX, e.stageY - lastY);
                lastX = e.stageX; lastY = e.stageY;
            }
            @Override public void touchUp(InputEvent e, float x, float y, int p, KeyCode b){
                Core.settings.put("tp-x", TerrainPresetsFrag.this.x);
                Core.settings.put("tp-top", TerrainPresetsFrag.this.y + getHeight());
            }
        });
    }

    private void rebuild(){
        float top = y + height;
        list.clear();
        if(!collapsed){
            list.pane(p -> {
                //все строки одной ширины (по самой длинной), кнопки справа - ровным столбцом
                p.defaults().growX().fillX().pad(2f);
                if(presets.isEmpty()){
                    p.add("Empty. Alt + select area, then save.").color(Pal.gray).wrap().width(200f);
                }
                for(Schematic s : presets){
                    p.table(Styles.black3, row -> {
                        row.button(b -> {
                            b.left();
                            b.add(new SchematicsDialog.SchematicImage(s)).size(40f).padRight(6f);
                            b.add(s.name() + " [lightgray]" + s.width + "x" + s.height).left().ellipsis(true).growX().padRight(6f);
                        }, Styles.flatBordert, () -> control.input.useSchematic(s)).growX().height(48f);
                        row.button(Icon.pencil, Styles.cleari, () -> rename(s)).size(40f).tooltip("Rename");
                        row.button(Icon.trash, Styles.cleari, () ->
                            ui.showConfirm("Delete preset \"" + s.name() + "\"?", () -> delete(s))
                        ).size(40f);
                    }).row();
                }
            }).maxHeight(Core.graphics.getHeight() * 0.6f).maxWidth(Core.graphics.getWidth() * 0.45f).scrollX(false).update(pane -> {
                // Отдаём колесо мыши камере, когда курсор не над окном
                if(pane.hasScroll()){
                    Element hover = Core.scene.getHoverElement();
                    if(hover == null || !hover.isDescendantOf(pane)) Core.scene.setScrollFocus(null);
                }
            });
        }
        pack();
        //верхний край (заголовок) не двигается, список растёт / сжимается вниз
        if(positioned) setPosition(x, Math.max(0, top - height));
    }

    private void rename(Schematic s){
        ui.showTextInput("Rename preset", "Name", 64, s.name(), name -> {
            if(name.trim().isEmpty() || s.file == null) return;
            try{
                s.tags.put("name", name.trim());
                Schematics.write(s, s.file);
                presets.sort(Structs.comparing(o -> o.name().toLowerCase()));
                rebuild();
            }catch(Throwable e){
                Log.err("Failed to rename terrain preset", e);
                ui.showException("Failed to rename preset", e);
            }
        });
    }

    private void saveFromSelection(){
        Schematic last = control.input.lastSchematic;
        if(last == null) return;
        ui.showTextInput("Save preset", "Name", 64, "", name -> {
            if(name.trim().isEmpty()) return;
            try{
                last.tags.put("name", name.trim());
                dir.mkdirs();
                Fi file = dir.child(Strings.sanitizeFilename(name.trim()) + "_" + Time.millis() + "." + schematicExtension);
                Schematics.write(last, file);
                Schematic loaded = Schematics.read(file);
                loaded.file = file;
                presets.add(loaded);
                rebuild();
            }catch(Throwable e){
                Log.err("Failed to save terrain preset", e);
                ui.showException("Failed to save preset", e);
            }
        });
    }

    private void delete(Schematic s){
        if(s.file != null) s.file.delete();
        presets.remove(s);
        if(schematics.hasPreview(s)) schematics.previews().remove(s).dispose();
        rebuild();
    }

    private void load(){
        presets.clear();
        if(!dir.exists()) return;
        for(Fi file : dir.list()){
            if(!file.extEquals(schematicExtension)) continue;
            try{
                Schematic s = Schematics.read(file);
                s.file = file;
                presets.add(s);
            }catch(Throwable e){
                Log.err("Failed to load terrain preset @", file.name());
                Log.err(e);
            }
        }
        presets.sort(Structs.comparing(s -> s.name().toLowerCase()));
    }
}
