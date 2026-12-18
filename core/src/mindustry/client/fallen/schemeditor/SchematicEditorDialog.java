package mindustry.client.fallen.schemeditor;

import arc.*;
import arc.graphics.*;
import arc.scene.style.*;
import arc.scene.ui.*;
import arc.scene.ui.layout.*;
import arc.util.*;
import mindustry.game.*;
import mindustry.game.Schematic.*;
import mindustry.gen.*;
import mindustry.graphics.*;
import mindustry.ui.*;
import mindustry.ui.dialogs.*;
import mindustry.world.*;
import mindustry.world.blocks.logic.*;
import mindustry.world.meta.*;

import static mindustry.Vars.*;

/** Pocket schematic editor dialog: block palette, real-time canvas, configuration pane and tools. */
public class SchematicEditorDialog extends BaseDialog{
    private @Nullable SchematicEditor editor;
    private @Nullable SchematicEditorCanvas canvas;
    private @Nullable Table blockTable, configPane;
    private @Nullable TextField searchField;
    private String search = "";
    private int lastConfigRevision = -1;

    public SchematicEditorDialog(){
        super("");
        setFillParent(true);
        shouldPause = true;
        addCloseListener();
        hidden(() -> {
            if(editor != null){
                editor.flushSave();
                editor.close();
                editor = null;
            }
            if(canvas != null){
                canvas.disposeBuffer();
                canvas = null;
            }
            lastConfigRevision = -1;
            blockTable = null;
            configPane = null;
            searchField = null;
            cont.clear();
            buttons.clearChildren();
        });
    }

    public void show(Schematic source){
        if(editor != null){
            editor.flushSave();
            editor.close();
            editor = null;
        }
        if(canvas != null){
            canvas.disposeBuffer();
            canvas = null;
        }

        editor = new SchematicEditor(source, this::modelChanged);
        canvas = new SchematicEditorCanvas(editor);
        lastConfigRevision = editor.configRevision;

        cont.clear();
        title.setText("[[" + Core.bundle.get("schematic") + "] " + source.name());

        cont.label(() -> {
            SchematicEditor ed = editor;
            if(ed == null) return "";
            return "[accent]" + ed.displayName() + " [lightgray]" +
                    Core.bundle.format("schematic.info", ed.schem.width, ed.schem.height, ed.schem.tiles.size) +
                    (ed.isSaved() ? " [green]" + Core.bundle.get("client.schematic.editor.saved") : "");
        }).padBottom(4f).row();

        cont.table(main -> {
            main.table(this::buildPalette).width(230f).growY().padRight(4f);
            main.table(center -> {
                center.table(this::buildTools).growX().padBottom(4f).row();
                center.add(canvas).grow().row();
            }).grow().padRight(4f);
            configPane = new Table();
            configPane.top().left();
            main.table(t -> t.pane(p -> p.add(configPane).growX()).grow()).width(280f).growY();
        }).grow().row();

        buttons.clearChildren();
        buttons.defaults().size(56f, 56f);
        buttons.button(Icon.undo, Styles.cleari, () -> {
            if(editor != null) editor.undo();
        }).disabled(b -> editor == null || !editor.canUndo()).tooltip("@client.schematic.editor.undo");

        buttons.button(Icon.redo, Styles.cleari, () -> {
            if(editor != null) editor.redo();
        }).disabled(b -> editor == null || !editor.canRedo()).tooltip("@client.schematic.editor.redo");

        buttons.button(Icon.refresh, Styles.cleari, () -> {
            if(editor == null) return;
            if(editor.selection.isEmpty()) editor.rotateAll();
            else editor.rotateSelection();
        }).tooltip("@client.schematic.editor.rotate");

        buttons.button(Icon.resize, Styles.cleari, () -> {
            if(editor != null) editor.trimBounds();
        }).tooltip("@client.schematic.editor.trim");

        buttons.button(Icon.zoom, Styles.cleari, () -> {
            if(canvas != null) canvas.resetView();
        }).tooltip("@client.schematic.editor.resetview");

        buttons.button("@close", Icon.cancel, this::hide).size(120f, 56f);

        rebuildBlocks();
        rebuildConfig();
        show();
        Core.scene.setKeyboardFocus(canvas);
    }

    /** Lightweight model refresh: dynamic labels update via suppliers; rebuild config pane when selection/config changes. */
    private void modelChanged(){
        SchematicEditor ed = editor;
        if(ed == null) return;
        if(ed.configRevision != lastConfigRevision){
            lastConfigRevision = ed.configRevision;
            Core.app.post(this::rebuildConfig);
        }
    }

    private void buildTools(Table t){
        t.defaults().size(48f, 40f);
        toolButton(t, Icon.move, SchematicEditor.Tool.select, "@client.schematic.editor.tool.select");
        toolButton(t, Icon.hammer, SchematicEditor.Tool.place, "@client.schematic.editor.tool.place");
        toolButton(t, Icon.trash, SchematicEditor.Tool.erase, "@client.schematic.editor.tool.erase");
        toolButton(t, Icon.link, SchematicEditor.Tool.link, "@client.schematic.editor.tool.link");
        t.label(() -> {
            SchematicEditor ed = editor;
            if(ed == null || ed.placeBlock == null) return "";
            if(ed.tool == SchematicEditor.Tool.place && ed.placeBlock.rotate){
                return ed.placeBlock.localizedName + " [lightgray](" + (ed.placeRotation * 90) + "°)";
            }
            return ed.placeBlock.localizedName;
        }).color(Pal.accent).padLeft(8f);
    }

    private void toolButton(Table t, Drawable icon, SchematicEditor.Tool tool, String tooltip){
        t.button(icon, Styles.selecti, () -> {
            if(editor == null) return;
            editor.tool = tool;
            if(tool != SchematicEditor.Tool.link) editor.linkSource = null;
            if(canvas != null) Core.scene.setKeyboardFocus(canvas);
        }).checked(b -> editor != null && editor.tool == tool).tooltip(tooltip);
    }

    private void buildPalette(Table t){
        t.top();
        searchField = new TextField();
        searchField.setText(search);
        searchField.setMessageText("@schematic.search");
        searchField.changed(() -> {
            if(searchField != null){
                search = searchField.getText();
                rebuildBlocks();
            }
        });
        t.add(searchField).growX().padBottom(4f).row();

        t.pane(p -> blockTable = p).grow().row();
    }

    private void rebuildBlocks(){
        if(blockTable == null) return;
        blockTable.clear();
        String text = search.trim().toLowerCase();
        int i = 0;
        for(Block block : content.blocks()){
            if(!block.placeablePlayer || !block.inEditor || block.isHidden() || !block.isVisible()) continue;
            if(block.buildVisibility == BuildVisibility.debugOnly) continue;
            if(!text.isEmpty() && !block.localizedName.toLowerCase().contains(text)) continue;

            ImageButton button = new ImageButton(new TextureRegionDrawable(block.uiIcon), Styles.clearNoneTogglei);
            button.resizeImage(8 * 4f);
            button.clicked(() -> {
                if(editor == null) return;
                editor.placeBlock = block;
                editor.tool = SchematicEditor.Tool.place;
                editor.linkSource = null;
                if(canvas != null) Core.scene.setKeyboardFocus(canvas);
            });
            button.update(() -> button.setChecked(editor != null && editor.placeBlock == block && editor.tool == SchematicEditor.Tool.place));
            blockTable.add(button).size(44f).tooltip(block.localizedName);
            if(++i % 4 == 0) blockTable.row();
        }
    }

    private void rebuildConfig(){
        if(configPane == null || editor == null) return;
        configPane.clear();
        Stile t = editor.configTile;
        if(t == null){
            configPane.add("@client.schematic.editor.noselect").color(Color.lightGray).wrap().growX().pad(8f);
            return;
        }

        // Single-column layout: wrap icon + title in a sub-table so lower controls use the full pane width.
        configPane.table(h -> {
            h.left();
            h.image(t.block.uiIcon).size(40f).padRight(6f);
            h.label(() -> t.block.localizedName).color(Pal.accent).wrap().growX();
        }).growX().pad(4f).row();

        Building v = editor.virtual();
        if(t.block instanceof LogicBlock){
            // LogicBlock.buildConfiguration's extra buttons send packets directly; use the safe code dialog instead
            configPane.button("@client.schematic.editor.editcode", Icon.pencil, () -> {
                Building cur = editor == null ? null : editor.virtual();
                if(cur instanceof LogicBlock.LogicBuild logic) logic.showEditDialog();
            }).growX().pad(4f).row();
        }else if(v != null && t.block.configurable){
            Table ct = new Table();
            v.buildConfiguration(ct);
            configPane.add(ct).growX().pad(4f).row();
        }

        if(t.block.configurations.containsKey(Boolean.class) && v != null){
            configPane.button("@client.schematic.editor.toggle", () -> {
                Building curBuild = editor == null ? null : editor.virtual();
                if(curBuild == null) return;
                Object cur = curBuild.config();
                curBuild.configure(!(cur instanceof Boolean b && b));
            }).update(b -> {
                Building curBuild = editor == null ? null : editor.virtual();
                boolean on = curBuild != null && curBuild.config() instanceof Boolean val && val;
                b.setText(Core.bundle.get("client.schematic.editor.toggle") + ": " + (on ? "[green]ON" : "[scarlet]OFF"));
            }).growX().pad(4f).row();
        }

        if(editor.isLinkBlock(t.block)){
            configPane.add("@client.schematic.editor.linkhint").color(Color.lightGray).wrap().growX().pad(4f).row();
            configPane.button("@client.schematic.editor.link", Icon.link, () -> {
                if(editor == null) return;
                editor.tool = SchematicEditor.Tool.link;
                editor.linkSource = t;
                if(canvas != null) Core.scene.setKeyboardFocus(canvas);
            }).growX().pad(4f).row();
        }

        if(t.block.rotate){
            configPane.button("@client.schematic.editor.rotateblock", Icon.refresh, () -> {
                if(editor != null) editor.rotateTile(t);
            }).growX().pad(4f).row();
        }
        configPane.button("@client.schematic.editor.deleteblock", Icon.trash, () -> {
            if(editor == null) return;
            editor.selection.clear();
            editor.selection.add(t);
            editor.eraseSelection();
        }).growX().pad(4f).row();
    }
}