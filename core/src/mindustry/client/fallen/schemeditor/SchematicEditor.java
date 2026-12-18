package mindustry.client.fallen.schemeditor;

import arc.func.*;
import arc.math.*;
import arc.math.geom.*;
import arc.struct.*;
import arc.util.*;
import mindustry.entities.units.*;
import mindustry.game.*;
import mindustry.game.Schematic.*;
import mindustry.gen.*;
import mindustry.type.*;
import mindustry.world.*;
import mindustry.world.blocks.distribution.*;
import mindustry.world.blocks.logic.*;
import mindustry.world.blocks.logic.LogicBlock.*;
import mindustry.world.blocks.payloads.*;
import mindustry.world.blocks.power.*;

import java.io.*;
import java.util.zip.*;

import static mindustry.Vars.*;

/**
 * Model and controller for the pocket schematic editor. Owns a private working copy of the source
 * schematic, undo/redo history, copy-on-first-edit autosave and the virtual building used to reuse
 * vanilla block configuration UIs. Never mutates the source unless it is itself a "(copy)" schematic.
 */
public class SchematicEditor{
    public enum Tool{select, place, erase, link}

    public final Schematic source;
    /** Private working copy; becomes the registered saved schematic on first edit (unless editing a copy in place). */
    public final Schematic schem;
    /** Dialog UI refresh; callers inside touch dispatch must post it. */
    public final Runnable onChanged;

    public Tool tool = Tool.select;
    public @Nullable Block placeBlock;
    public byte placeRotation;
    public @Nullable Seq<Stile> clipboard;
    public final Seq<Stile> selection = new Seq<>();
    public @Nullable Stile linkSource;
    public @Nullable Stile configTile;
    /** Canvas must re-render its FrameBuffer. */
    public boolean dirty = true;
    /** Incremented whenever configTile or virtual building changes so UI stays synced. */
    public int configRevision;
    /** Origin shift from the latest place() call so canvas can keep viewport anchored. */
    public int lastShiftX, lastShiftY;

    private final Seq<Snapshot> undoStack = new Seq<>(), redoStack = new Seq<>();
    private String lastKey = "";
    private long lastPushTime;
    private @Nullable Schematic saved;
    private boolean inPlace;
    private boolean pendingSave;
    private @Nullable Building virtual;
    private @Nullable Stile virtualTile;
    private static @Nullable SchematicEditor active;

    private static final int historyLimit = 100;

    public SchematicEditor(Schematic source, Runnable onChanged){
        this.source = source;
        this.onChanged = onChanged;

        StringMap tags = new StringMap();
        for(var e : source.tags.entries()) tags.put(e.key, e.value);
        tags.remove("steamid"); // a copy must not claim the original's workshop page
        schem = new Schematic(copyTiles(source.tiles), tags, Math.max(1, source.width), Math.max(1, source.height));
        schem.labels.addAll(source.labels);
        active = this;
    }

    //region history

    private static class Snapshot{
        final int width, height;
        final Seq<Stile> tiles;

        Snapshot(Schematic s){
            width = s.width;
            height = s.height;
            tiles = copyTiles(s.tiles);
        }

        void restore(Schematic s){
            s.width = width;
            s.height = height;
            s.tiles.clear();
            s.tiles.addAll(copyTiles(tiles));
        }
    }

    public static Seq<Stile> copyTiles(Seq<Stile> tiles){
        return tiles.map(t -> new Stile(t.block, t.x, t.y, copyConfig(t.config), t.rotation));
    }

    public static Object copyConfig(Object c){
        if(c instanceof Point2 p) return p.cpy();
        if(c instanceof Point2[] a){
            Point2[] out = new Point2[a.length];
            for(int i = 0; i < a.length; i++) out[i] = a[i].cpy();
            return out;
        }
        if(c instanceof byte[] b) return b.clone();
        return c;
    }

    /** Push an undo snapshot. Rapid repeats of the same config key coalesce so typing does not flood the stack. */
    public void pushHistory(String key){
        long now = Time.millis();
        if(key.startsWith("config:") && key.equals(lastKey) && now - lastPushTime < 1000 && !undoStack.isEmpty()){
            lastPushTime = now;
            return;
        }
        undoStack.add(new Snapshot(schem));
        if(undoStack.size > historyLimit) undoStack.remove(0);
        redoStack.clear();
        lastKey = key;
        lastPushTime = now;
    }

    public boolean canUndo(){
        return !undoStack.isEmpty();
    }

    public boolean canRedo(){
        return !redoStack.isEmpty();
    }

    public void undo(){
        if(undoStack.isEmpty()) return;
        redoStack.add(new Snapshot(schem));
        undoStack.pop().restore(schem);
        invalidateRefs();
        afterChange(true, false);
    }

    public void redo(){
        if(redoStack.isEmpty()) return;
        undoStack.add(new Snapshot(schem));
        redoStack.pop().restore(schem);
        invalidateRefs();
        afterChange(true, false);
    }

    private void invalidateRefs(){
        selection.clear();
        linkSource = null;
        closeConfig();
    }

    //endregion
    //region change / autosave

    private void afterChange(boolean saveNow, boolean syncConfig){
        dirty = true;
        if(syncConfig) syncVirtual();
        if(saveNow){
            autosave();
        }else{
            pendingSave = true;
        }
        onChanged.run();
    }

    public void flushSave(){
        if(pendingSave){
            autosave();
        }
    }

    private void autosave(){
        pendingSave = false;
        boolean justCreated = false;
        if(saved == null){
            String name = targetName();
            if(inPlace){
                saved = source;
            }else{
                schem.tags.put("name", name);
                schematics.add(schem); // assigns file and writes the .msch
                saved = schem;
                justCreated = true;
            }
        }

        if(inPlace){
            source.tiles.clear();
            source.tiles.addAll(copyTiles(schem.tiles));
            source.width = schem.width;
            source.height = schem.height;
            schematics.saveChanges(source);
            invalidatePreview(source);
        }else{
            if(!justCreated) schematics.saveChanges(schem);
            invalidatePreview(schem);
        }
    }

    private String targetName(){
        String base = source.name();
        // Only edit in-place if the source is an actual writable user schematic file.
        if(isCopyName(base) && source.file != null && source.mod == null && schematics.all().contains(source, true)){
            inPlace = true;
            return base;
        }
        String name = base + " (copy)";
        int n = 2;
        while(nameTaken(name)){
            name = base + " (copy " + n++ + ")";
        }
        return name;
    }

    private boolean nameTaken(String name){
        return schematics.all().contains(s -> s.name().equals(name));
    }

    public static boolean isCopyName(String name){
        return name.endsWith(" (copy)") || name.matches(".* \\(copy \\d+\\)");
    }

    private void invalidatePreview(Schematic s){
        if(schematics.hasPreview(s)) schematics.previews().remove(s).dispose();
    }

    public boolean isSaved(){
        return saved != null;
    }

    public String displayName(){
        return saved == null ? source.name() : saved.name();
    }

    public void close(){
        if(active == this) active = null;
        closeConfig();
    }

    //endregion
    //region tile queries

    public static int offset(Stile t){
        return -(t.block.size - 1)/2;
    }

    public static boolean covers(Stile t, int x, int y){
        int s = t.block.size, off = offset(t);
        return x >= t.x + off && x < t.x + off + s && y >= t.y + off && y < t.y + off + s;
    }

    public static boolean coversAt(Stile t, int tx, int ty, int x, int y){
        int s = t.block.size, off = offset(t);
        return x >= tx + off && x < tx + off + s && y >= ty + off && y < ty + off + s;
    }

    public @Nullable Stile tileAt(int x, int y){
        for(int i = schem.tiles.size - 1; i >= 0; i--){
            Stile t = schem.tiles.get(i);
            if(covers(t, x, y)) return t;
        }
        return null;
    }

    public static boolean overlaps(Stile t, int rx, int ry, int rw, int rh){
        int off = offset(t), ts = t.block.size;
        return rx < t.x + off + ts && rx + rw > t.x + off && ry < t.y + off + ts && ry + rh > t.y + off;
    }

    private static boolean tilesOverlap(Stile a, Stile b){
        int oa = offset(a), sa = a.block.size;
        return overlaps(b, a.x + oa, a.y + oa, sa, sa);
    }

    //endregion
    //region operations

    public @Nullable Stile place(int x, int y, boolean history, boolean saveNow){
        lastShiftX = 0;
        lastShiftY = 0;
        Block b = placeBlock;
        if(b == null) return null;

        int s = b.size, off = -(s - 1)/2;
        int minX = x + off, minY = y + off;
        int maxX = minX + s - 1, maxY = minY + s - 1;
        int shiftX = minX < 0 ? -minX : 0;
        int shiftY = minY < 0 ? -minY : 0;
        int newW = Math.max(schem.width + shiftX, maxX + 1 + shiftX);
        int newH = Math.max(schem.height + shiftY, maxY + 1 + shiftY);
        if(newW > maxSchematicSize || newH > maxSchematicSize) return null;

        if(history) pushHistory("place");

        Seq<Stile> doomed = schem.tiles.select(t -> overlaps(t, minX, minY, s, s));
        if(!doomed.isEmpty()){
            schem.tiles.removeAll(doomed, true);
            selection.removeAll(doomed, true);
            repairLinks(doomed);
            if(configTile != null && doomed.contains(configTile, true)) closeConfig();
            if(linkSource != null && doomed.contains(linkSource, true)) linkSource = null;
        }

        Object cfg = initialConfig(b);
        Stile nt = new Stile(b, x, y, cfg, placeRotation);
        schem.tiles.add(nt);

        if(shiftX > 0 || shiftY > 0){
            for(Stile t : schem.tiles){
                t.x = (short)(t.x + shiftX);
                t.y = (short)(t.y + shiftY);
            }
            lastShiftX = shiftX;
            lastShiftY = shiftY;
        }
        schem.width = newW;
        schem.height = newH;

        afterChange(saveNow, true);
        return nt;
    }

    public void updateTileRotation(Stile t, byte rotation){
        if(!t.block.rotate || t.rotation == rotation) return;
        t.rotation = rotation;
        dirty = true;
        if(t == configTile) syncVirtual();
    }

    private Object initialConfig(Block b){
        if(isLinkBlock(b)){
            // Avoid copying stale world-relative Point2 or LogicLinks from previous gameplay placement
            if(b instanceof LogicBlock && b.nextConfig() instanceof byte[] data){
                return logicWithLinks(data, Seq::clear);
            }
            return null;
        }
        return copyConfig(b.nextConfig());
    }

    public boolean erase(int x, int y, boolean history, boolean saveNow){
        Seq<Stile> doomed = schem.tiles.select(t -> covers(t, x, y));
        if(doomed.isEmpty()) return false;

        if(history) pushHistory("erase");
        schem.tiles.removeAll(doomed, true);
        selection.removeAll(doomed, true);
        repairLinks(doomed);
        if(configTile != null && doomed.contains(configTile, true)) closeConfig();
        if(linkSource != null && doomed.contains(linkSource, true)) linkSource = null;
        afterChange(saveNow, true);
        return true;
    }

    public void eraseSelection(){
        if(selection.isEmpty()) return;
        pushHistory("erase");
        Seq<Stile> doomed = selection.copy();
        schem.tiles.removeAll(doomed, true);
        selection.clear();
        repairLinks(doomed);
        if(configTile != null && doomed.contains(configTile, true)) closeConfig();
        if(linkSource != null && doomed.contains(linkSource, true)) linkSource = null;
        afterChange(true, true);
    }

    public void moveSelection(int dx, int dy){
        lastShiftX = 0;
        lastShiftY = 0;
        if(selection.isEmpty() || (dx == 0 && dy == 0)) return;

        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE;
        for(Stile t : schem.tiles){
            boolean sel = selection.contains(t, true);
            int off = offset(t), s = t.block.size;
            int tx = t.x + (sel ? dx : 0), ty = t.y + (sel ? dy : 0);
            minX = Math.min(minX, tx + off);
            minY = Math.min(minY, ty + off);
            maxX = Math.max(maxX, tx + off + s - 1);
            maxY = Math.max(maxY, ty + off + s - 1);
        }
        int shiftX = minX < 0 ? -minX : 0;
        int shiftY = minY < 0 ? -minY : 0;
        int newW = Math.max(schem.width + shiftX, maxX + 1 + shiftX);
        int newH = Math.max(schem.height + shiftY, maxY + 1 + shiftY);
        if(newW > maxSchematicSize || newH > maxSchematicSize) return;

        pushHistory("move");

        // Keep absolute link targets for links crossing the selection boundary (including LogicBlock links)
        for(Stile t : schem.tiles){
            boolean srcMoved = selection.contains(t, true);
            t.config = transformPoints(t.block, t.config, p -> {
                int ax = t.x + p.x, ay = t.y + p.y;
                boolean dstMoved = selection.contains(s -> covers(s, ax, ay));
                if(srcMoved && !dstMoved){
                    p.x -= dx;
                    p.y -= dy;
                }else if(!srcMoved && dstMoved){
                    p.x += dx;
                    p.y += dy;
                }
            });
        }

        for(Stile t : selection){
            t.x = (short)(t.x + dx);
            t.y = (short)(t.y + dy);
        }

        // Remove unselected tiles overlapped by the moved selection
        Seq<Stile> doomed = new Seq<>();
        for(Stile t : schem.tiles){
            if(selection.contains(t, true)) continue;
            if(selection.contains(sel -> tilesOverlap(sel, t))) doomed.add(t);
        }
        if(!doomed.isEmpty()){
            schem.tiles.removeAll(doomed, true);
            repairLinks(doomed);
            if(configTile != null && doomed.contains(configTile, true)) closeConfig();
            if(linkSource != null && doomed.contains(linkSource, true)) linkSource = null;
        }

        if(shiftX > 0 || shiftY > 0){
            for(Stile t : schem.tiles){
                t.x = (short)(t.x + shiftX);
                t.y = (short)(t.y + shiftY);
            }
            lastShiftX = shiftX;
            lastShiftY = shiftY;
        }
        schem.width = newW;
        schem.height = newH;
        afterChange(true, true);
    }

    public void rotateTile(Stile t){
        if(!t.block.rotate) return;
        pushHistory("rotate");
        t.rotation = (byte)Mathf.mod(t.rotation + 1, 4);
        afterChange(true, true);
    }

    public void rotateAll(){
        if(schem.tiles.isEmpty() && schem.width == schem.height) return;
        pushHistory("rotate");
        int oldW = schem.width, oldH = schem.height;
        float cx = (oldW - 1) * 0.5f * tilesize, cy = (oldH - 1) * 0.5f * tilesize;
        float nx = (oldH - 1) * 0.5f * tilesize, ny = (oldW - 1) * 0.5f * tilesize;

        for(Stile t : schem.tiles){
            t.config = transformPoints(t.block, t.config, p -> {
                int lx = p.x;
                p.x = -p.y;
                p.y = lx;
            });
            float wx = t.x * tilesize + t.block.offset - cx;
            float wy = t.y * tilesize + t.block.offset - cy;
            float rx = -wy, ry = wx;
            t.x = (short)Mathf.round((rx + nx - t.block.offset) / tilesize);
            t.y = (short)Mathf.round((ry + ny - t.block.offset) / tilesize);
            t.rotation = (byte)Mathf.mod(t.rotation + 1, 4);
        }
        schem.width = oldH;
        schem.height = oldW;
        expandAll();
        afterChange(true, true);
    }

    public void rotateSelection(){
        if(selection.isEmpty()) return;
        pushHistory("rotate");

        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE;
        ObjectMap<Stile, Point2> oldPos = new ObjectMap<>();
        for(Stile t : selection){
            oldPos.put(t, new Point2(t.x, t.y));
            int off = offset(t), s = t.block.size;
            minX = Math.min(minX, t.x + off);
            minY = Math.min(minY, t.y + off);
            maxX = Math.max(maxX, t.x + off + s - 1);
            maxY = Math.max(maxY, t.y + off + s - 1);
        }

        int selW = maxX - minX + 1, selH = maxY - minY + 1;
        float cx = (minX + maxX) * 0.5f * tilesize, cy = (minY + maxY) * 0.5f * tilesize;
        float nx = (minX + (selH - 1) * 0.5f) * tilesize, ny = (minY + (selW - 1) * 0.5f) * tilesize;

        for(Stile t : selection){
            float wx = t.x * tilesize + t.block.offset - cx;
            float wy = t.y * tilesize + t.block.offset - cy;
            float rx = -wy, ry = wx;
            t.x = (short)Mathf.round((rx + nx - t.block.offset) / tilesize);
            t.y = (short)Mathf.round((ry + ny - t.block.offset) / tilesize);
            t.rotation = (byte)Mathf.mod(t.rotation + 1, 4);
        }

        for(Stile t : schem.tiles){
            boolean srcMoved = oldPos.containsKey(t);
            Point2 srcOld = srcMoved ? oldPos.get(t) : null;
            t.config = transformPoints(t.block, t.config, p -> {
                int ax = (srcMoved ? srcOld.x : t.x) + p.x;
                int ay = (srcMoved ? srcOld.y : t.y) + p.y;
                Stile dst = null;
                Point2 dstOld = null;
                for(var e : oldPos.entries()){
                    if(coversAt(e.key, e.value.x, e.value.y, ax, ay)){
                        dst = e.key;
                        dstOld = e.value;
                        break;
                    }
                }
                boolean dstMoved = dst != null;
                if(srcMoved && dstMoved){
                    int lx = p.x;
                    p.x = -p.y;
                    p.y = lx;
                }else if(srcMoved){
                    p.x = srcOld.x + p.x - t.x;
                    p.y = srcOld.y + p.y - t.y;
                }else if(dstMoved){
                    p.x += dst.x - dstOld.x;
                    p.y += dst.y - dstOld.y;
                }
            });
        }

        // Drop any unselected tiles overlapped by the rotated selection
        Seq<Stile> doomed = new Seq<>();
        for(Stile t : schem.tiles){
            if(selection.contains(t, true)) continue;
            if(selection.contains(sel -> tilesOverlap(sel, t))) doomed.add(t);
        }
        if(!doomed.isEmpty()){
            schem.tiles.removeAll(doomed, true);
            repairLinks(doomed);
            if(configTile != null && doomed.contains(configTile, true)) closeConfig();
            if(linkSource != null && doomed.contains(linkSource, true)) linkSource = null;
        }

        expandAll();
        afterChange(true, true);
    }

    public void trimBounds(){
        if(schem.tiles.isEmpty()) return;
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE;
        for(Stile t : schem.tiles){
            int off = offset(t), s = t.block.size;
            minX = Math.min(minX, t.x + off);
            minY = Math.min(minY, t.y + off);
            maxX = Math.max(maxX, t.x + off + s - 1);
            maxY = Math.max(maxY, t.y + off + s - 1);
        }
        int newW = maxX - minX + 1, newH = maxY - minY + 1;
        if(minX == 0 && minY == 0 && schem.width == newW && schem.height == newH) return;

        pushHistory("trim");
        for(Stile t : schem.tiles){
            t.x = (short)(t.x - minX);
            t.y = (short)(t.y - minY);
        }
        schem.width = newW;
        schem.height = newH;
        afterChange(true, true);
    }

    private void expandAll(){
        int minX = 0, minY = 0, maxX = schem.width - 1, maxY = schem.height - 1;
        for(Stile t : schem.tiles){
            int off = offset(t), s = t.block.size;
            minX = Math.min(minX, t.x + off);
            minY = Math.min(minY, t.y + off);
            maxX = Math.max(maxX, t.x + off + s - 1);
            maxY = Math.max(maxY, t.y + off + s - 1);
        }
        if(minX < 0){
            for(Stile t : schem.tiles) t.x = (short)(t.x - minX);
            maxX -= minX;
        }
        if(minY < 0){
            for(Stile t : schem.tiles) t.y = (short)(t.y - minY);
            maxY -= minY;
        }
        schem.width = Math.min(maxSchematicSize, Math.max(1, maxX + 1));
        schem.height = Math.min(maxSchematicSize, Math.max(1, maxY + 1));
    }

    /** Drop links pointing at removed tiles. */
    private void repairLinks(Seq<Stile> removed){
        for(Stile t : schem.tiles){
            t.config = filterPoints(t.block, t.config, p -> {
                int ax = t.x + p.x, ay = t.y + p.y;
                boolean gone = removed.contains(r -> covers(r, ax, ay));
                boolean still = schem.tiles.contains(r -> covers(r, ax, ay));
                return !gone || still;
            });
        }
    }

    //endregion
    //region point config helpers

    /** Transforms Point2, Point2[] and LogicBlock link offsets without mutating shared config objects. */
    public static Object transformPoints(Block block, Object config, Cons<Point2> transformer){
        if(config instanceof Point2 p){
            Point2 out = p.cpy();
            transformer.get(out);
            return out;
        }else if(config instanceof Point2[] points){
            Point2[] out = new Point2[points.length];
            for(int i = 0; i < points.length; i++){
                out[i] = points[i].cpy();
                transformer.get(out[i]);
            }
            return out;
        }else if(block instanceof LogicBlock && config instanceof byte[] data){
            return logicWithLinks(data, links -> {
                for(LogicLink l : links){
                    Tmp.p1.set(l.x, l.y);
                    transformer.get(Tmp.p1);
                    l.x = (short)Tmp.p1.x;
                    l.y = (short)Tmp.p1.y;
                }
            });
        }
        return config;
    }

    /** Like transformPoints, but drops points rejected by keep; returns null when a single link is dropped. */
    public static Object filterPoints(Block block, Object config, Boolf<Point2> keep){
        if(config instanceof Point2 p){
            return keep.get(p) ? p : null;
        }else if(config instanceof Point2[] points){
            Seq<Point2> out = new Seq<>();
            for(Point2 p : points){
                if(keep.get(p)) out.add(p);
            }
            return out.toArray(Point2.class);
        }else if(block instanceof LogicBlock && config instanceof byte[] data){
            return logicWithLinks(data, links -> links.removeAll(l -> !keep.get(Tmp.p1.set(l.x, l.y))));
        }
        return config;
    }

    /** Decompress logic config, mutate its relative links, recompress. Returns input on malformed data. */
    public static byte[] logicWithLinks(byte[] data, Cons<Seq<LogicLink>> mutator){
        try(DataInputStream stream = new DataInputStream(new InflaterInputStream(new ByteArrayInputStream(data)))){
            stream.read(); // version
            int bytelen = stream.readInt();
            byte[] bytes = new byte[bytelen];
            stream.readFully(bytes);
            int total = stream.readInt();
            Seq<LogicLink> links = new Seq<>();
            for(int i = 0; i < total; i++){
                String name = stream.readUTF();
                short x = stream.readShort(), y = stream.readShort();
                links.add(new LogicLink(x, y, name, true));
            }
            mutator.get(links);
            return LogicBlock.compress(bytes, links);
        }catch(IOException e){
            return data;
        }
    }

    /** Read-only decompression of logic links (avoids recompressing zlib). */
    public static void readLogicLinks(byte[] data, Seq<LogicLink> out){
        try(DataInputStream stream = new DataInputStream(new InflaterInputStream(new ByteArrayInputStream(data)))){
            stream.read(); // version
            int bytelen = stream.readInt();
            if(stream.skipBytes(bytelen) < bytelen){
                // Fallback if skipBytes advances partially
                byte[] skip = new byte[bytelen];
                stream.readFully(skip);
            }
            int total = stream.readInt();
            for(int i = 0; i < total; i++){
                String name = stream.readUTF();
                short x = stream.readShort(), y = stream.readShort();
                out.add(new LogicLink(x, y, name, true));
            }
        }catch(IOException ignored){}
    }

    public static Seq<Point2> linkPoints(Stile t){
        Seq<Point2> out = new Seq<>();
        if(t.config instanceof Point2 p){
            out.add(p);
        }else if(t.config instanceof Point2[] points){
            out.addAll(points);
        }else if(t.block instanceof LogicBlock && t.config instanceof byte[] data){
            Seq<LogicLink> links = new Seq<>();
            readLogicLinks(data, links);
            for(LogicLink l : links) out.add(new Point2(l.x, l.y));
        }
        return out;
    }

    //endregion
    //region links

    public boolean isLinkBlock(Block b){
        return b instanceof PowerNode || b instanceof ItemBridge || b instanceof MassDriver || b instanceof PayloadMassDriver || b instanceof LogicBlock;
    }

    public boolean canLink(Stile src, Stile dst){
        if(src == dst) return false;
        Block b = src.block;
        float dst2 = Mathf.dst2(src.x, src.y, dst.x, dst.y);
        if(b instanceof PowerNode node){
            if(!(dst.block.hasPower || dst.block instanceof PowerNode)) return false;
            if(dst2 > node.laserRange * node.laserRange) return false;
            return linkPoints(src).size < node.maxNodes || hasLink(src, dst);
        }
        if(b instanceof ItemBridge bridge){
            return dst.block == b && (src.x == dst.x || src.y == dst.y) && dst2 <= bridge.range * bridge.range;
        }
        if(b instanceof MassDriver driver){
            return dst.block == b && dst2 * tilesize * tilesize <= driver.range * driver.range;
        }
        if(b instanceof PayloadMassDriver driver){
            return dst.block == b && dst2 * tilesize * tilesize <= driver.range * driver.range;
        }
        if(b instanceof LogicBlock logic){
            return logic.privileged || dst2 * tilesize * tilesize <= logic.range * logic.range;
        }
        return false;
    }

    private boolean hasLink(Stile src, Stile dst){
        int dx = dst.x - src.x, dy = dst.y - src.y;
        return linkPoints(src).contains(p -> p.x == dx && p.y == dy);
    }

    /** Link tool click on a target tile. Toggles multi-links, replaces single links. */
    public void toggleLink(Stile src, int tx, int ty){
        Stile dst = tileAt(tx, ty);
        if(dst == null || !canLink(src, dst)) return;
        pushHistory("link");
        int dx = dst.x - src.x, dy = dst.y - src.y;
        Block b = src.block;

        if(b instanceof PowerNode){
            Seq<Point2> points = linkPoints(src);
            if(points.contains(p -> p.x == dx && p.y == dy)){
                points.removeAll(p -> p.x == dx && p.y == dy);
            }else{
                points.add(new Point2(dx, dy));
            }
            src.config = points.toArray(Point2.class);
        }else if(b instanceof LogicBlock){
            String name = linkName(src, dst);
            byte[] data = src.config instanceof byte[] cur ? cur : LogicBlock.compress("", new Seq<>());
            src.config = logicWithLinks(data, links -> {
                if(links.contains(l -> l.x == dx && l.y == dy)){
                    links.removeAll(l -> l.x == dx && l.y == dy);
                }else{
                    links.add(new LogicLink(dx, dy, name, true));
                }
            });
        }else{
            // single-link blocks: click the current target to clear
            if(src.config instanceof Point2 p && p.x == dx && p.y == dy){
                src.config = null;
            }else{
                src.config = new Point2(dx, dy);
            }
        }
        afterChange(true, true);
    }

    private String linkName(Stile src, Stile dst){
        String base = LogicBlock.getLinkName(dst.block);
        Seq<LogicLink> existing = new Seq<>();
        if(src.config instanceof byte[] data){
            readLogicLinks(data, existing);
        }
        int max = 0;
        for(LogicLink l : existing){
            if(l.name.startsWith(base)){
                try{
                    max = Math.max(max, Integer.parseInt(l.name.substring(base.length())));
                }catch(NumberFormatException ignored){}
            }
        }
        return base + (max + 1);
    }

    //endregion
    //region configuration

    /** Hook called from BuildingComp.configure; only intercepts the editor's own virtual building. */
    public static boolean interceptConfig(Building build, Object value){
        SchematicEditor ed = active;
        if(ed == null || ed.virtual != build) return false;
        ed.applyConfig(value);
        return true;
    }

    public void openConfig(Stile t){
        closeConfig();
        configTile = t;
        Team team = player != null ? player.team() : Team.sharded;
        virtual = t.block.newBuilding().create(t.block, team);
        // init with shouldAdd=false sets tile/rotation/position without registering the entity anywhere
        virtual.init(new Tile(t.x, t.y), team, false, t.rotation);
        // some config UIs (e.g. MessageBlock) guard on tile.build == this; satisfy that for the virtual building
        virtual.tile.build = virtual;
        virtualTile = t;
        if(t.config != null) applyToVirtual(virtual, t.config);
        configRevision++;
    }

    public void closeConfig(){
        if(configTile == null && virtual == null && virtualTile == null) return;
        configTile = null;
        virtual = null;
        virtualTile = null;
        configRevision++;
    }

    //region clipboard

    public void copyToClipboard(Seq<Stile> tiles){
        if(tiles.isEmpty()){
            clipboard = null;
            return;
        }
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE;
        for(Stile t : tiles){
            int off = offset(t), s = t.block.size;
            minX = Math.min(minX, t.x + off);
            minY = Math.min(minY, t.y + off);
            maxX = Math.max(maxX, t.x + off + s - 1);
            maxY = Math.max(maxY, t.y + off + s - 1);
        }
        int cx = (minX + maxX) / 2, cy = (minY + maxY) / 2;
        Seq<Stile> out = copyTiles(tiles);
        for(Stile t : out){
            t.x = (short)(t.x - cx);
            t.y = (short)(t.y - cy);
        }
        clipboard = out;
        placeBlock = null;
        onChanged.run();
    }

    public void clearClipboard(){
        if(clipboard == null) return;
        clipboard = null;
        onChanged.run();
    }

    public void rotateClipboard(){
        if(clipboard == null || clipboard.isEmpty()) return;
        for(Stile t : clipboard){
            int nx = -t.y;
            int ny = t.x;
            t.x = (short)nx;
            t.y = (short)ny;
            if(t.block.rotate){
                t.rotation = (byte)Mathf.mod(t.rotation + 1, 4);
            }
            if(t.config != null){
                t.config = transformPoints(t.block, t.config, p -> {
                    int px = -p.y;
                    p.y = p.x;
                    p.x = px;
                });
            }
        }
        onChanged.run();
    }

    public void pasteClipboard(int x, int y){
        lastShiftX = 0;
        lastShiftY = 0;
        if(clipboard == null || clipboard.isEmpty()) return;

        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE;
        for(Stile t : clipboard){
            int off = offset(t), s = t.block.size;
            minX = Math.min(minX, x + t.x + off);
            minY = Math.min(minY, y + t.y + off);
            maxX = Math.max(maxX, x + t.x + off + s - 1);
            maxY = Math.max(maxY, y + t.y + off + s - 1);
        }

        int shiftX = minX < 0 ? -minX : 0;
        int shiftY = minY < 0 ? -minY : 0;
        int newW = Math.max(schem.width + shiftX, maxX + 1 + shiftX);
        int newH = Math.max(schem.height + shiftY, maxY + 1 + shiftY);
        if(newW > maxSchematicSize || newH > maxSchematicSize) return;

        pushHistory("paste");

        if(shiftX > 0 || shiftY > 0){
            for(Stile t : schem.tiles){
                t.x = (short)(t.x + shiftX);
                t.y = (short)(t.y + shiftY);
            }
            lastShiftX = shiftX;
            lastShiftY = shiftY;
        }
        schem.width = newW;
        schem.height = newH;

        for(Stile t : clipboard){
            int tx = x + t.x + shiftX;
            int ty = y + t.y + shiftY;
            int off = offset(t), s = t.block.size;
            if(schem.tiles.contains(e -> overlaps(e, tx + off, ty + off, s, s))) continue;
            schem.tiles.add(new Stile(t.block, tx, ty, copyConfig(t.config), t.rotation));
        }

        afterChange(true, true);
    }

    //endregion

    private void syncVirtual(){
        if(configTile == null) return;
        if(!schem.tiles.contains(configTile, true)){
            closeConfig();
            return;
        }
        openConfig(configTile);
    }

    public @Nullable Building virtual(){
        return virtual;
    }

    private void applyConfig(Object value){
        if(virtual == null || virtualTile == null) return;
        pushHistory("config:" + System.identityHashCode(virtualTile));
        applyToVirtual(virtual, value);
        virtualTile.config = copyConfig(virtual.config());
        afterChange(true, false);
    }

    /**
     * Applies config through the block's canonical configurations map, deliberately skipping
     * Building.configured overrides: fork overrides (e.g. LogicBuild attemwarfare) send packets
     * and whisper at real-world coordinates, which must never happen for a virtual building.
     */
    private void applyToVirtual(Building b, Object value){
        Class<?> type = value == null ? void.class : value.getClass().isAnonymousClass() ? value.getClass().getSuperclass() : value.getClass();
        if(value instanceof Item) type = Item.class;
        if(value instanceof Block) type = Block.class;
        if(value instanceof Liquid) type = Liquid.class;
        if(value instanceof UnitType) type = UnitType.class;

        // privileged processors only accept config in editor mode; enable it briefly for the virtual building
        boolean editorHack = b.block instanceof LogicBlock logic && logic.privileged && !state.rules.editor;
        if(editorHack) state.rules.editor = true;
        try{
            if(b.block.configurations.containsKey(type)){
                b.block.configurations.get(type).get(b, value);
            }else if(value instanceof Building other){
                Object conf = other.config();
                if(conf != null && !(conf instanceof Building)) applyToVirtual(b, conf);
            }
        }finally{
            if(editorHack) state.rules.editor = false;
        }
    }

    //endregion
}