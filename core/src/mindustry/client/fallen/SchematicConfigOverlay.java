package mindustry.client.fallen;

import arc.*;
import arc.graphics.*;
import arc.scene.ui.*;
import arc.scene.ui.layout.*;
import arc.struct.*;
import arc.util.*;
import mindustry.game.*;
import mindustry.game.Schematic.*;
import mindustry.gen.*;
import mindustry.ui.*;
import mindustry.world.blocks.logic.*;

import static mindustry.Vars.*;

/** Buttons over the schematic preview that copy message text / processor code (port of the schematicparse mod) */
public class SchematicConfigOverlay extends WidgetGroup{
    /** Toggled from the schematic info dialog, kept between dialogs */
    public static boolean shown = false;

    private static final int padding = 2; // Same as Schematics.padding, the preview has 1 empty tile around the schematic
    private static final int previewLines = 15;

    private static TextButton.TextButtonStyle style;

    private final Schematic schem;
    private final Seq<Stile> tiles = new Seq<>();

    public SchematicConfigOverlay(Schematic schem){
        this.schem = schem;
        visible(() -> shown);
        if(style == null) style = new TextButton.TextButtonStyle(Styles.flatt){{ up = Styles.black5; }}; // See-through so the block stays visible

        for(Stile tile : schem.tiles){
            String text;
            if(tile.block instanceof MessageBlock && tile.config instanceof String s){
                text = s;
            }else if(tile.block instanceof LogicBlock && tile.config instanceof byte[] data){
                text = LogicBlock.decompress(data);
            }else continue;
            if(text.isEmpty()) continue;

            boolean logic = tile.block instanceof LogicBlock;
            TextButton b = new TextButton(String.valueOf(Iconc.paste), style);
            b.getLabel().setWrap(false);
            b.getLabel().setColor(logic ? Color.sky : Color.white);
            b.clicked(() -> {
                Core.app.setClipboardText(text);
                ui.showInfoFade("@copied");
            });
            b.addListener(new Tooltip(t -> t.background(Styles.black8).margin(6f).add(preview(text, logic)).left()));
            addChild(b);
            tiles.add(tile);
        }
    }

    public boolean isEmpty(){
        return tiles.isEmpty();
    }

    private static String preview(String text, boolean logic){
        if(!logic) return text;
        String[] lines = text.split("\n");
        if(lines.length <= previewLines) return text;
        return String.join("\n", java.util.Arrays.copyOfRange(lines, 0, previewLines)) + "\n[lightgray]... (" + lines.length + ")";
    }

    @Override
    public void layout(){
        // Mirrors the Scaling.fit + centering of the SchematicImage under us
        float tiles = Math.min(width / (schem.width + padding), height / (schem.height + padding));
        float ox = (width - tiles * (schem.width + padding)) / 2f, oy = (height - tiles * (schem.height + padding)) / 2f;

        for(int i = 0; i < this.tiles.size; i++){
            Stile tile = this.tiles.get(i);
            float size = Math.max(tile.block.size * tiles, Scl.scl(14f));
            float cx = ox + (tile.x + padding / 2f + 0.5f + tile.block.offset / tilesize) * tiles;
            float cy = oy + (tile.y + padding / 2f + 0.5f + tile.block.offset / tilesize) * tiles;
            ((TextButton)getChildren().get(i)).setBounds(cx - size / 2f, cy - size / 2f, size, size);
        }
    }
}
