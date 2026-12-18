package mindustry.client.fallen.schemeditor;

import arc.*;
import arc.graphics.*;
import arc.graphics.g2d.*;
import arc.graphics.gl.*;
import arc.input.*;
import arc.math.*;
import arc.math.geom.*;
import arc.scene.*;
import arc.scene.event.*;
import arc.scene.ui.layout.Scl;
import arc.struct.*;
import arc.util.*;
import mindustry.entities.units.*;
import mindustry.game.Schematic.*;
import mindustry.gen.*;
import mindustry.graphics.*;
import mindustry.input.*;
import mindustry.input.InputHandler.*;
import mindustry.world.*;
import mindustry.world.blocks.power.*;

import static mindustry.Vars.*;

/**
 * Real-time editor canvas. Renders the working schematic into a reusable FrameBuffer via BuildPlan
 * (rebuilt only when the model is dirty), then draws grid, links, selection, hover and ghost on top.
 * Supports zoom (wheel), pan (middle mouse / space+drag) and the select/place/erase/link tools.
 */
public class SchematicEditorCanvas extends Element{
    private static final int maxRes = 32; // native sprite resolution per tile
    private static final int minRes = 8;
    private static final int maxBufferDim = 4096;
    private static final int padding = 2; // empty tiles around the schematic, matches Schematics.padding
    private static final float minZoom = 0.2f, maxZoom = 12f;

    public final SchematicEditor editor;
    private @Nullable FrameBuffer buffer;

    private float zoom = 0f; // 0 = auto-fit
    private float panX, panY;
    private int hoverX = Integer.MIN_VALUE, hoverY = Integer.MIN_VALUE;

    private boolean panning, placing, erasing, rightErasing, moving, selecting, copying, movedDragged;
    private float lastX, lastY;
    private int lastPlaceX, lastPlaceY;
    private @Nullable Stile lastPlacedTile, clickedTile;
    private int moveStartX, moveStartY, moveDX, moveDY;
    private int selStartX, selStartY, selEndX, selEndY;

    private final TextureRegion bufferRegion = new TextureRegion();
    private final Tile emptyTile = new Tile(0, 0);
    private final Mat savedProj = new Mat(), savedTrans = new Mat();
    private final Seq<LinkLine> cachedLinks = new Seq<>();

    private static class LinkLine{
        final float sx, sy, ex, ey;
        final boolean power, valid;

        LinkLine(float sx, float sy, float ex, float ey, boolean power, boolean valid){
            this.sx = sx;
            this.sy = sy;
            this.ex = ex;
            this.ey = ey;
            this.power = power;
            this.valid = valid;
        }
    }

    public SchematicEditorCanvas(SchematicEditor editor){
        this.editor = editor;

        addListener(new InputListener(){
            @Override
            public boolean touchDown(InputEvent event, float x, float y, int pointer, KeyCode button){
                Core.scene.setKeyboardFocus(SchematicEditorCanvas.this);
                setHover(x, y);
                if(hoverX == Integer.MIN_VALUE) return false;

                if(button == KeyCode.mouseLeft && Core.input.keyDown(KeyCode.space)){
                    panning = true;
                    lastX = x;
                    lastY = y;
                    return true;
                }
                if(button == KeyCode.mouseMiddle){
                    Stile t = editor.tileAt(hoverX, hoverY);
                    if(t != null){
                        editor.clearClipboard();
                        editor.placeBlock = t.block;
                        editor.placeRotation = t.rotation;
                        editor.tool = SchematicEditor.Tool.place;
                        Core.app.post(editor.onChanged);
                    }
                    return true;
                }
                if(button == KeyCode.mouseRight){
                    if(editor.clipboard != null){
                        editor.clearClipboard();
                    }else if(editor.tool == SchematicEditor.Tool.place && editor.placeBlock != null){
                        editor.placeBlock = null;
                        editor.tool = SchematicEditor.Tool.select;
                        Core.app.post(editor.onChanged);
                    }else if(editor.tool == SchematicEditor.Tool.link && editor.linkSource != null){
                        editor.linkSource = null;
                        Core.app.post(editor.onChanged);
                    }else{
                        editor.erase(hoverX, hoverY, true, false);
                        rightErasing = true;
                    }
                    return true;
                }
                if(button != KeyCode.mouseLeft) return false;

                if(Core.input.keyDown(Binding.schematicSelect)){
                    selecting = true;
                    copying = true;
                    selStartX = selEndX = hoverX;
                    selStartY = selEndY = hoverY;
                    return true;
                }
                if(editor.clipboard != null){
                    int oldW = editor.schem.width, oldH = editor.schem.height;
                    editor.pasteClipboard(hoverX, hoverY);
                    compensatePan(oldW, oldH, editor.lastShiftX, editor.lastShiftY);
                    return true;
                }

                switch(editor.tool){
                    case select -> {
                        if(Core.input.shift()){
                            selecting = true;
                            selStartX = selEndX = hoverX;
                            selStartY = selEndY = hoverY;
                            return true;
                        }
                        Stile t = editor.tileAt(hoverX, hoverY);
                        if(t != null){
                            clickedTile = t;
                            if(!editor.selection.contains(t, true)){
                                editor.selection.clear();
                                editor.selection.add(t);
                                editor.openConfig(t);
                                Core.app.post(editor.onChanged);
                            }
                            moving = true;
                            movedDragged = false;
                            moveStartX = hoverX;
                            moveStartY = hoverY;
                            moveDX = moveDY = 0;
                        }else{
                            clickedTile = null;
                            selecting = true;
                            selStartX = selEndX = hoverX;
                            selStartY = selEndY = hoverY;
                        }
                    }
                    case place -> {
                        lastPlacedTile = placeAndKeepView(hoverX, hoverY, true, false);
                        if(lastPlacedTile != null){
                            placing = true;
                            lastPlaceX = hoverX;
                            lastPlaceY = hoverY;
                        }
                    }
                    case erase -> {
                        editor.erase(hoverX, hoverY, true, false);
                        erasing = true;
                    }
                    case link -> {
                        if(editor.linkSource == null){
                            Stile t = editor.tileAt(hoverX, hoverY);
                            if(t != null && editor.isLinkBlock(t.block)){
                                editor.linkSource = t;
                                Core.app.post(editor.onChanged);
                            }
                        }else{
                            editor.toggleLink(editor.linkSource, hoverX, hoverY);
                        }
                    }
                }
                return true;
            }

            @Override
            public void touchDragged(InputEvent event, float x, float y, int pointer){
                if(panning){
                    panX += x - lastX;
                    panY += y - lastY;
                    lastX = x;
                    lastY = y;
                    return;
                }
                setHover(x, y);
                if(hoverX == Integer.MIN_VALUE) return;

                if(placing){
                    if(hoverX != lastPlaceX || hoverY != lastPlaceY){
                        placeStrokeTo(hoverX, hoverY);
                    }
                }else if(erasing || rightErasing){
                    editor.erase(hoverX, hoverY, false, false);
                }else if(moving){
                    moveDX = hoverX - moveStartX;
                    moveDY = hoverY - moveStartY;
                    if(moveDX != 0 || moveDY != 0) movedDragged = true;
                }else if(selecting){
                    selEndX = hoverX;
                    selEndY = hoverY;
                }
            }

            @Override
            public void touchUp(InputEvent event, float x, float y, int pointer, KeyCode button){
                if(button == KeyCode.mouseMiddle || (panning && button == KeyCode.mouseLeft)){
                    panning = false;
                }
                if(button == KeyCode.mouseRight && rightErasing){
                    rightErasing = false;
                    editor.flushSave();
                }
                if(button == KeyCode.mouseLeft){
                    if(placing){
                        placing = false;
                        lastPlacedTile = null;
                        editor.flushSave();
                    }
                    if(erasing){
                        erasing = false;
                        editor.flushSave();
                    }
                    if(moving){
                        moving = false;
                        if(moveDX != 0 || moveDY != 0){
                            int oldW = editor.schem.width, oldH = editor.schem.height;
                            editor.moveSelection(moveDX, moveDY);
                            compensatePan(oldW, oldH, editor.lastShiftX, editor.lastShiftY);
                        }else if(!movedDragged && clickedTile != null && !Core.input.shift()){
                            // Single click inside a multi-selection collapses selection to that block and opens its config
                            if(editor.selection.size != 1 || editor.configTile != clickedTile){
                                editor.selection.clear();
                                editor.selection.add(clickedTile);
                                editor.openConfig(clickedTile);
                                Core.app.post(editor.onChanged);
                            }
                        }
                        clickedTile = null;
                        moveDX = moveDY = 0;
                    }
                    if(selecting){
                        selecting = false;
                        if(copying){
                            copying = false;
                            finishCopySelection();
                        }else{
                            finishSelection();
                        }
                    }
                }
            }

            @Override
            public boolean mouseMoved(InputEvent event, float x, float y){
                setHover(x, y);
                return false;
            }

            @Override
            public boolean scrolled(InputEvent event, float x, float y, float amountX, float amountY){
                if(editor.tool == SchematicEditor.Tool.place && editor.placeBlock != null && editor.placeBlock.rotate && !Core.input.ctrl()){
                    editor.placeRotation = (byte)Mathf.mod(editor.placeRotation + (amountY > 0 ? -1 : 1), 4);
                    Core.app.post(editor.onChanged);
                    return true;
                }
                zoomAt(x, y, amountY > 0 ? 1f / 1.15f : 1.15f);
                return true;
            }

            @Override
            public boolean keyDown(InputEvent event, KeyCode keycode){
                if(Core.input.ctrl() && keycode == KeyCode.z){
                    if(Core.input.shift()) editor.redo();
                    else editor.undo();
                    return true;
                }
                if(Core.input.ctrl() && keycode == KeyCode.y){
                    editor.redo();
                    return true;
                }
                if(keycode == KeyCode.r || Core.input.keyTap(Binding.rotate)){
                    if(editor.clipboard != null){
                        editor.rotateClipboard();
                    }else if(editor.tool == SchematicEditor.Tool.place){
                        editor.placeRotation = (byte)Mathf.mod(editor.placeRotation + 1, 4);
                    }else if(editor.selection.size == 1){
                        editor.rotateTile(editor.selection.first());
                    }else if(editor.selection.size > 1){
                        editor.rotateSelection();
                    }
                    return true;
                }
                if(keycode == KeyCode.backspace){
                    editor.eraseSelection();
                    return true;
                }
                if(keycode == KeyCode.escape){
                    if(editor.clipboard != null){
                        editor.clearClipboard();
                        return true;
                    }
                    if(editor.tool == SchematicEditor.Tool.place && editor.placeBlock != null){
                        editor.placeBlock = null;
                        editor.tool = SchematicEditor.Tool.select;
                        Core.app.post(editor.onChanged);
                        return true;
                    }
                    if(editor.linkSource != null){
                        editor.linkSource = null;
                        Core.app.post(editor.onChanged);
                        return true;
                    }
                    if(!editor.selection.isEmpty() || editor.configTile != null){
                        editor.selection.clear();
                        editor.closeConfig();
                        Core.app.post(editor.onChanged);
                        return true;
                    }
                    // Let Dialog's close listener handle Escape when nothing is selected
                    return false;
                }
                return false;
            }
        });
    }

    //region coordinates & strokes

    private float baseTile(){
        if(width <= 0f || height <= 0f) return 0f;
        int w = Math.max(1, editor.schem.width), h = Math.max(1, editor.schem.height);
        return Math.max(1f, Math.min(width / (w + padding), height / (h + padding)));
    }

    private float tileSize(){
        float base = baseTile();
        return base <= 0f ? 0f : base * (zoom <= 0f ? 1f : zoom);
    }

    private float originX(float ts){
        return x + width / 2f - editor.schem.width / 2f * ts + panX;
    }

    private float originY(float ts){
        return y + height / 2f - editor.schem.height / 2f * ts + panY;
    }

    private void setHover(float lx, float ly){
        float ts = tileSize();
        if(ts <= 0f){
            hoverX = hoverY = Integer.MIN_VALUE;
            return;
        }
        hoverX = Mathf.floor((lx - originX(ts)) / ts);
        hoverY = Mathf.floor((ly - originY(ts)) / ts);
    }

    private void zoomAt(float lx, float ly, float factor){
        float ts0 = tileSize();
        if(ts0 <= 0f) return;
        float fx = (lx - originX(ts0)) / ts0 - 0.5f;
        float fy = (ly - originY(ts0)) / ts0 - 0.5f;
        zoom = Mathf.clamp((zoom <= 0f ? 1f : zoom) * factor, minZoom, maxZoom);
        float ts1 = tileSize();
        panX = lx - (fx + 0.5f) * ts1 - x - width / 2f + editor.schem.width / 2f * ts1;
        panY = ly - (fy + 0.5f) * ts1 - y - height / 2f + editor.schem.height / 2f * ts1;
    }

    public void resetView(){
        zoom = 0f;
        panX = panY = 0f;
    }

    private void finishCopySelection(){
        int minX = Math.min(selStartX, selEndX), maxX = Math.max(selStartX, selEndX);
        int minY = Math.min(selStartY, selEndY), maxY = Math.max(selStartY, selEndY);
        Seq<Stile> tiles = editor.schem.tiles.select(t -> SchematicEditor.overlaps(t, minX, minY, maxX - minX + 1, maxY - minY + 1));
        editor.copyToClipboard(tiles);
    }

    private void compensatePan(int oldW, int oldH, int shiftX, int shiftY){
        if(zoom <= 0f) return; // auto-fit stays centered automatically
        float ts = tileSize();
        if(ts <= 0f) return;
        int dW = editor.schem.width - oldW;
        int dH = editor.schem.height - oldH;
        panX += (dW * 0.5f - shiftX) * ts;
        panY += (dH * 0.5f - shiftY) * ts;
    }

    private @Nullable Stile placeAndKeepView(int tx, int ty, boolean history, boolean saveNow){
        int oldW = editor.schem.width, oldH = editor.schem.height;
        Stile placed = editor.place(tx, ty, history, saveNow);
        if(placed != null){
            compensatePan(oldW, oldH, editor.lastShiftX, editor.lastShiftY);
            hoverX += editor.lastShiftX;
            hoverY += editor.lastShiftY;
            lastPlaceX += editor.lastShiftX;
            lastPlaceY += editor.lastShiftY;
        }
        return placed;
    }

    private void placeStrokeTo(int targetX, int targetY){
        Block b = editor.placeBlock;
        if(b == null) return;
        int step = Math.max(1, b.size);
        int safety = 0;
        while((lastPlaceX != targetX || lastPlaceY != targetY) && safety++ < 256){
            int dx = targetX - lastPlaceX, dy = targetY - lastPlaceY;
            int nx = lastPlaceX, ny = lastPlaceY;
            if(Math.abs(dx) >= Math.abs(dy)){
                nx += Integer.signum(dx) * Math.min(step, Math.abs(dx));
            }else{
                ny += Integer.signum(dy) * Math.min(step, Math.abs(dy));
            }
            autoRotate(lastPlaceX, lastPlaceY, nx, ny);
            if(lastPlacedTile != null && b.rotate && b.size == 1 && lastPlacedTile.block == b){
                editor.updateTileRotation(lastPlacedTile, editor.placeRotation);
            }
            Stile placed = placeAndKeepView(nx, ny, false, false);
            if(placed == null) break;
            lastPlacedTile = placed;
            lastPlaceX = placed.x;
            lastPlaceY = placed.y;
        }
    }

    private void autoRotate(int x0, int y0, int x1, int y1){
        Block b = editor.placeBlock;
        if(b == null || !b.rotate || b.size > 1) return;
        int dx = x1 - x0, dy = y1 - y0;
        if(dx == 0 && dy == 0) return;
        if(Math.abs(dx) >= Math.abs(dy)){
            editor.placeRotation = (byte)(dx > 0 ? 0 : 2);
        }else{
            editor.placeRotation = (byte)(dy > 0 ? 1 : 3);
        }
    }

    private void finishSelection(){
        int minX = Math.min(selStartX, selEndX), maxX = Math.max(selStartX, selEndX);
        int minY = Math.min(selStartY, selEndY), maxY = Math.max(selStartY, selEndY);
        int rw = maxX - minX + 1, rh = maxY - minY + 1;
        editor.selection.clear();
        for(Stile t : editor.schem.tiles){
            if(SchematicEditor.overlaps(t, minX, minY, rw, rh)) editor.selection.add(t);
        }
        if(editor.selection.size == 1){
            editor.openConfig(editor.selection.first());
        }else{
            editor.closeConfig();
        }
        Core.app.post(editor.onChanged);
    }

    //endregion
    //region rendering

    private void rebuild(){
        int wt = editor.schem.width + padding, ht = editor.schem.height + padding;
        int res = Math.max(minRes, Math.min(maxRes, maxBufferDim / Math.max(1, Math.max(wt, ht))));
        int w = wt * res, h = ht * res;
        if(buffer == null || buffer.getWidth() != w || buffer.getHeight() != h){
            if(buffer != null) buffer.dispose();
            buffer = new FrameBuffer(w, h);
        }

        Draw.flush();
        savedProj.set(Draw.proj());
        savedTrans.set(Draw.trans());
        Draw.reset();

        buffer.begin(Color.clear);
        try{
            // y-down ortho + normal draw reproduces the vanilla preview orientation (y-up on screen)
            Draw.proj().setOrtho(0, buffer.getHeight(), buffer.getWidth(), -buffer.getHeight());

            Seq<BuildPlan> plans = editor.schem.tiles.map(t -> new BuildPlan(t.x, t.y, t.rotation, t.block, t.config){
                @Override
                public Tile tile(){
                    emptyTile.x = (short)x;
                    emptyTile.y = (short)y;
                    return emptyTile;
                }
            });
            plans.each(p -> {
                p.animScale = 1f;
                p.worldContext = false;
            });
            QueryEachable each = new QueryEachable(null, plans);

            Draw.trans().scale((float)res / tilesize, (float)res / tilesize).translate(tilesize * 1.5f, tilesize * 1.5f);
            plans.each(p -> p.block.drawPlanRegion(p, each));
            plans.each(p -> p.block.drawPlanConfigTop(p, each));
        }finally{
            Draw.flush();
            Draw.trans().idt();
            buffer.end();
            Draw.proj(savedProj);
            Draw.trans(savedTrans);
            Draw.reset();
        }

        rebuildLinkCache();
    }

    private void rebuildLinkCache(){
        cachedLinks.clear();
        for(Stile t : editor.schem.tiles){
            Seq<Point2> points = SchematicEditor.linkPoints(t);
            if(points.isEmpty()) continue;
            float sx = t.x + 0.5f, sy = t.y + 0.5f;
            boolean power = t.block instanceof PowerNode;
            for(Point2 p : points){
                int ax = t.x + p.x, ay = t.y + p.y;
                boolean valid = editor.tileAt(ax, ay) != null;
                cachedLinks.add(new LinkLine(sx, sy, ax + 0.5f, ay + 0.5f, power, valid));
            }
        }
    }

    @Override
    public void act(float delta){
        super.act(delta);
        if(Core.scene != null && Core.scene.getKeyboardFocus() == this){
            float ax = Core.input.axis(Binding.moveX);
            float ay = Core.input.axis(Binding.moveY);
            if(ax != 0f || ay != 0f){
                float speed = Scl.scl(400f) * delta;
                panX -= ax * speed;
                panY -= ay * speed;
            }
        }
    }

    public void draw(){
        if(editor.dirty){
            rebuild();
            editor.dirty = false;
        }
        if(buffer == null) return;

        float ts = tileSize();
        if(ts <= 0f) return;
        float ox = originX(ts), oy = originY(ts);
        float sw = editor.schem.width * ts, sh = editor.schem.height * ts;

        Draw.color(Pal.darkerGray);
        Fill.crect(x, y, width, height);

        if(clipBegin(x, y, width, height)){
            Draw.color();
            float bw = (editor.schem.width + padding) * ts, bh = (editor.schem.height + padding) * ts;
            bufferRegion.set(buffer.getTexture());
            Draw.rect(bufferRegion, ox - ts + bw / 2f, oy - ts + bh / 2f, bw, bh);

            drawGrid(ox, oy, ts, sw, sh);
            drawLinks(ox, oy, ts);
            drawSelection(ox, oy, ts);
            drawHover(ox, oy, ts);

            Draw.color(Pal.gray);
            Lines.stroke(Scl.scl(1f));
            Lines.rect(ox, oy, sw, sh);
            Draw.reset();
            clipEnd();
        }
    }

    private void drawGrid(float ox, float oy, float ts, float sw, float sh){
        if(ts < 6f) return;
        Draw.color(Pal.gray, 0.25f);
        Lines.stroke(Scl.scl(1f));
        for(int tx = 0; tx <= editor.schem.width; tx++){
            Lines.line(ox + tx * ts, oy, ox + tx * ts, oy + sh);
        }
        for(int ty = 0; ty <= editor.schem.height; ty++){
            Lines.line(ox, oy + ty * ts, ox + sw, oy + ty * ts);
        }
        Draw.color();
    }

    private void drawLinks(float ox, float oy, float ts){
        if(cachedLinks.isEmpty()) return;
        Lines.stroke(Scl.scl(1.5f));
        for(LinkLine l : cachedLinks){
            float sx = ox + l.sx * ts, sy = oy + l.sy * ts;
            float ex = ox + l.ex * ts, ey = oy + l.ey * ts;
            Draw.color(l.valid ? (l.power ? Pal.powerLight : Pal.accent) : Pal.remove, 0.7f);
            Lines.line(sx, sy, ex, ey);
            Fill.square(ex, ey, Scl.scl(2f));
        }
        Draw.color();
    }

    private void drawSelection(float ox, float oy, float ts){
        float offX = moving ? moveDX * ts : 0f, offY = moving ? moveDY * ts : 0f;
        for(Stile t : editor.selection){
            int s = t.block.size, off = SchematicEditor.offset(t);
            float rx = ox + (t.x + off) * ts + offX, ry = oy + (t.y + off) * ts + offY, rs = s * ts;
            if(moving && (moveDX != 0 || moveDY != 0)){
                Draw.color(1f, 1f, 1f, 0.6f);
                float icon = rs * 0.8f;
                Draw.rect(t.block.uiIcon, rx + rs / 2f, ry + rs / 2f, icon, icon, t.block.rotate ? t.rotation * 90f : 0f);
            }
            Draw.color(Pal.accent, 0.2f);
            Fill.crect(rx, ry, rs, rs);
            Draw.color(Pal.accent);
            Lines.stroke(Scl.scl(1.5f));
            Lines.rect(rx, ry, rs, rs);
        }
        if(selecting){
            int minX = Math.min(selStartX, selEndX), maxX = Math.max(selStartX, selEndX);
            int minY = Math.min(selStartY, selEndY), maxY = Math.max(selStartY, selEndY);
            float rx = ox + minX * ts, ry = oy + minY * ts, rw = (maxX - minX + 1) * ts, rh = (maxY - minY + 1) * ts;
            Draw.color(Pal.accent, 0.15f);
            Fill.crect(rx, ry, rw, rh);
            Draw.color(Pal.accent, 0.8f);
            Lines.stroke(Scl.scl(1f));
            Lines.rect(rx, ry, rw, rh);
        }
        Draw.color();
    }

    private void drawHover(float ox, float oy, float ts){
        if(editor.configTile != null){
            Stile t = editor.configTile;
            int s = t.block.size, off = SchematicEditor.offset(t);
            Draw.color(Pal.accent, 0.5f + Mathf.absin(Time.globalTime, 6f, 0.3f));
            Lines.stroke(Scl.scl(2f));
            Lines.rect(ox + (t.x + off) * ts, oy + (t.y + off) * ts, s * ts, s * ts);
        }

        if(hoverX == Integer.MIN_VALUE){
            Draw.color();
            return;
        }
        float cx = ox + (hoverX + 0.5f) * ts, cy = oy + (hoverY + 0.5f) * ts;

        if(editor.clipboard != null){
            for(Stile t : editor.clipboard){
                int tx = hoverX + t.x, ty = hoverY + t.y;
                int s = t.block.size, off = SchematicEditor.offset(t);
                boolean conflict = editor.schem.tiles.contains(e -> SchematicEditor.overlaps(e, tx + off, ty + off, s, s));
                float rx = ox + (tx + off) * ts, ry = oy + (ty + off) * ts, rs = s * ts;
                Draw.color(conflict ? Pal.remove : Pal.place, 0.3f);
                Fill.crect(rx, ry, rs, rs);
                Draw.color(conflict ? Pal.remove : Pal.place);
                Lines.stroke(Scl.scl(1.5f));
                Lines.rect(rx, ry, rs, rs);
                Draw.color(1f, 1f, 1f, 0.7f);
                float icon = rs * 0.8f;
                Draw.rect(t.block.uiIcon, rx + rs / 2f, ry + rs / 2f, icon, icon, t.block.rotate ? t.rotation * 90f : 0f);
            }
            Draw.color();
            return;
        }

        switch(editor.tool){
            case place -> {
                Block b = editor.placeBlock;
                if(b == null) break;
                int s = b.size, off = -(s - 1) / 2;
                boolean conflict = editor.schem.tiles.contains(t -> SchematicEditor.overlaps(t, hoverX + off, hoverY + off, s, s));
                float rx = ox + (hoverX + off) * ts, ry = oy + (hoverY + off) * ts, rs = s * ts;
                Draw.color(conflict ? Pal.remove : Pal.place, 0.3f);
                Fill.crect(rx, ry, rs, rs);
                Draw.color(conflict ? Pal.remove : Pal.place);
                Lines.stroke(Scl.scl(1.5f));
                Lines.rect(rx, ry, rs, rs);
                Draw.color(1f, 1f, 1f, 0.7f);
                float icon = rs * 0.8f;
                Draw.rect(b.uiIcon, rx + rs / 2f, ry + rs / 2f, icon, icon, b.rotate ? editor.placeRotation * 90f : 0f);
            }
            case erase -> {
                boolean any = false;
                for(Stile t : editor.schem.tiles){
                    if(!SchematicEditor.covers(t, hoverX, hoverY)) continue;
                    any = true;
                    int s = t.block.size, off = SchematicEditor.offset(t);
                    float rx = ox + (t.x + off) * ts, ry = oy + (t.y + off) * ts, rs = s * ts;
                    Draw.color(0f, 0f, 0f, 0.45f);
                    Fill.crect(rx, ry, rs, rs);
                    Draw.color(Pal.remove);
                    Lines.stroke(Scl.scl(1.5f));
                    Lines.rect(rx, ry, rs, rs);
                }
                if(!any){
                    Draw.color(Pal.gray, 0.4f);
                    Fill.crect(ox + hoverX * ts, oy + hoverY * ts, ts, ts);
                }
            }
            case link -> {
                if(editor.linkSource != null){
                    Stile src = editor.linkSource;
                    float sx = ox + (src.x + 0.5f) * ts, sy = oy + (src.y + 0.5f) * ts;
                    Draw.color(Pal.accent);
                    Lines.stroke(Scl.scl(2f));
                    Lines.rect(ox + (src.x + SchematicEditor.offset(src)) * ts, oy + (src.y + SchematicEditor.offset(src)) * ts, src.block.size * ts, src.block.size * ts);
                    Stile dst = editor.tileAt(hoverX, hoverY);
                    boolean ok = dst != null && editor.canLink(src, dst);
                    Draw.color(ok ? Pal.place : Pal.remove, 0.8f);
                    Lines.line(sx, sy, cx, cy);
                    Lines.stroke(Scl.scl(1.5f));
                    Lines.rect(ox + hoverX * ts, oy + hoverY * ts, ts, ts);
                }else{
                    Draw.color(Pal.accent, 0.4f);
                    Fill.crect(ox + hoverX * ts, oy + hoverY * ts, ts, ts);
                }
            }
            case select -> {
                Draw.color(Pal.accent, 0.25f);
                Fill.crect(ox + hoverX * ts, oy + hoverY * ts, ts, ts);
            }
        }
        Draw.color();
    }

    //endregion

    public void disposeBuffer(){
        if(buffer != null){
            buffer.dispose();
            buffer = null;
        }
    }
}