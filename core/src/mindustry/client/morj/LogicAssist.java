package mindustry.client.morj;

import arc.*;
import arc.graphics.*;
import arc.scene.ui.*;
import arc.scene.ui.layout.*;
import arc.util.*;
import mindustry.game.*;
import mindustry.graphics.*;
import mindustry.logic.*;
import mindustry.ui.*;
import mindustry.ui.dialogs.*;
import mindustry.world.blocks.logic.*;

import java.io.*;
import java.util.zip.*;

import static mindustry.Vars.*;

/** Memory grid, live processor variables, and one-shot schematic paste. */
public final class LogicAssist{
    private LogicAssist(){}

    public static boolean enabled(){
        return Core.settings.getBool("logicassist", true);
    }

    public static void fillVars(Table table, LExecutor exec){
        table.clearChildren();
        table.top();
        if(exec == null || exec.vars == null) return;
        table.add("@variables").color(Pal.accent).growX().left().pad(4f).row();
        table.pane(pane -> {
            pane.top().left();
            int shown = 0;
            for(LVar var : exec.vars){
                if(var == null || var.constant) continue;
                if(++shown > 48){
                    pane.add("...").left().row();
                    break;
                }
                pane.add(var.name).color(Pal.accent).width(78f).ellipsis(true).left();
                Label value = pane.add("").growX().left().get();
                value.setAlignment(Align.left);
                final String[] prev = {null};
                value.update(() -> {
                    String text = var.isobj ? LExecutor.PrintI.toString(var.objval) : formatNum(var.numval, 2);
                    if(text.length() > 22) text = text.substring(0, 22);
                    if(!text.equals(prev[0])){
                        boolean flash = prev[0] != null;
                        prev[0] = text;
                        value.setText(text);
                        if(flash) value.setColor(Pal.accent);
                    }else{
                        value.color.lerp(Color.white, 0.08f);
                    }
                });
                pane.row();
            }
        }).grow().scrollX(false);
    }

    public static String formatNum(double value, int decimals){
        if(decimals <= 0 || Math.abs(value - Math.rint(value)) < 1e-6){
            return Long.toString(Math.round(value));
        }
        return Strings.fixed((float)value, Math.min(decimals, 8));
    }

    /** Reads processor source out of a schematic config. Does not touch the placed block. */
    public static String codeOf(byte[] data){
        if(data == null || data.length == 0) return null;
        try(DataInputStream stream = new DataInputStream(new InflaterInputStream(new ByteArrayInputStream(data)))){
            stream.read();
            int length = stream.readInt();
            if(length <= 0 || length > 1024 * 512) return null;
            byte[] bytes = new byte[length];
            stream.readFully(bytes);
            return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        }catch(Exception ignored){
            return null;
        }
    }

    /** Processor code found in a saved schematic. */
    private static class Found{
        final String name, code;
        final boolean world;

        Found(String name, String code, boolean world){
            this.name = name;
            this.code = code;
            this.world = world;
        }
    }

    /** @param privileged the editor is open on a world processor: world processor code is listed first. */
    public static void pasteFromSchematic(LCanvas canvas, boolean privileged){
        arc.struct.Seq<Found> found = new arc.struct.Seq<>();
        for(Schematic schematic : schematics.all()){
            if(schematic.tiles == null) continue;
            // First regular and first world processor of every schematic.
            boolean regularDone = false, worldDone = false;
            for(Schematic.Stile stile : schematic.tiles){
                if(!(stile.block instanceof LogicBlock block) || !(stile.config instanceof byte[] data)) continue;
                boolean world = block.privileged;
                if(world ? worldDone : regularDone) continue;
                String code = codeOf(data);
                if(code == null || code.isEmpty()) continue;
                found.add(new Found(schematic.name(), code, world));
                if(world) worldDone = true;
                else regularDone = true;
                if(regularDone && worldDone) break;
            }
        }
        if(found.isEmpty()){
            ui.showInfoToast(Core.bundle.get("client.logic.pastenone"), 2f);
            return;
        }
        if(found.size == 1){
            load(canvas, found.first().code, found.first().name);
            return;
        }
        // Stable sort keeps the schematic order inside each group.
        found.sort(f -> f.world == privileged ? 0 : 1);

        BaseDialog dialog = new BaseDialog("@client.logic.pasteschem");
        Table list = new Table();
        String[] query = {""};
        boolean[] worldOnly = {privileged};
        Runnable rebuild = () -> {
            list.clearChildren();
            list.top();
            String q = query[0].trim().toLowerCase(java.util.Locale.ROOT);
            int shown = 0;
            for(Found f : found){
                if(worldOnly[0] && !f.world) continue;
                if(!q.isEmpty() && !Strings.stripColors(f.name).toLowerCase(java.util.Locale.ROOT).contains(q)) continue;
                if(++shown > 150){
                    list.add("...").row();
                    break;
                }
                list.button((f.world ? "[accent][WP][] " : "") + f.name, () -> {
                    load(canvas, f.code, f.name);
                    dialog.hide();
                }).growX().minHeight(42f).pad(2f).row();
            }
            if(shown == 0) list.add("@client.logic.pastenone").color(Color.lightGray).pad(8f);
        };
        dialog.cont.table(top -> {
            TextField search = top.field("", text -> {
                query[0] = text;
                rebuild.run();
            }).growX().get();
            search.setMessageText(Core.bundle.get("client.logic.pastesearch"));
            top.check("@client.logic.pasteworld", worldOnly[0], value -> {
                worldOnly[0] = value;
                rebuild.run();
            }).padLeft(8f);
            Core.app.post(search::requestKeyboard);
        }).width(520f).row();
        dialog.cont.pane(list).width(520f).grow().maxHeight(480f).scrollX(false);
        rebuild.run();
        dialog.addCloseButton();
        dialog.show();
    }

    private static void load(LCanvas canvas, String code, String name){
        try{
            canvas.load(code);
            ui.showInfoToast(Core.bundle.format("client.logic.pasted", name), 1.4f);
        }catch(Throwable error){
            ui.showException(error);
        }
    }
}
