package mindustry.client.fallen;

import arc.*;
import arc.graphics.*;
import arc.graphics.g2d.*;
import arc.math.*;
import arc.scene.*;
import arc.scene.event.*;
import arc.scene.ui.*;
import arc.scene.ui.layout.*;
import arc.struct.*;
import arc.util.*;
import mindustry.ctype.*;
import mindustry.game.EventType.*;
import mindustry.gen.*;
import mindustry.graphics.*;
import mindustry.type.*;
import mindustry.ui.*;
import mindustry.world.*;
import mindustry.world.blocks.defense.*;
import mindustry.world.blocks.environment.*;
import mindustry.world.blocks.power.*;
import mindustry.world.blocks.production.*;
import mindustry.world.blocks.units.*;
import mindustry.world.consumers.*;

import static mindustry.Vars.*;

/**
 * Анализатор производства в выделенной области.
 *
 * Схема расчёта (одинакова для входов и выходов):
 *  - max = номинальная скорость блока с учётом овердрайва (timeScale) и множителя атрибутов (efficiencyScale);
 *  - raw = та же формула, что использует сама игра в updateTile/updateConsumption (efficiency, lastDrillSpeed, ...);
 *  - cur = raw, сглаженный EMA по каждой постройке; стартует с текущего значения, а не с нуля.
 *
 * UI строится только при изменении набора строк; значения обновляются через setText у заранее созданных Label,
 * строки внутри выделения "липкие" — не исчезают, если значение временно упало в ноль.
 */
public class ProductionAnalyzerFrag{
    /** Постоянная времени сглаживания, тики. */
    private static final float smoothTicks = 90f;
    /** Сколько хранить состояние постройки, вышедшей из выделения, мс. */
    private static final long stateKeepMs = 5000;
    /** Частота обновления текста, мс. */
    private static final long labelUpdateMs = 100;
    private static final float eps = 0.0001f;
    private static final int maxProducers = 6;

    private static final int kindPower = 0, kindItem = 1, kindLiquid = 2;
    /** Бит "вход" в ключе потока: входы сортируются после выходов. */
    private static final int inputBit = 1 << 12;
    private static final int flowMask = (1 << 13) - 1;
    /** Ключи для энергии: производство и потребление. */
    private static final int powerOut = ck(kindPower, 0), powerIn = ck(kindPower, 0) | inputBit;

    private static final float colIcon = 22f, colName = 200f, colVal = 80f, colReq = 270f;
    private static final float panelWidth = colIcon + colName + colVal * 2f + colReq + 50f;

    private boolean visible = false, sessionActive = false, structureDirty = true;
    private long lastLabelUpdate = 0, lastEvict = 0;

    private Table summaryTable, contentTable;
    private Cell<ScrollPane> paneCell;

    /** Статистика по типам блоков (ключ — block.id). Объекты переиспользуются между кадрами. */
    private final IntMap<BlockStat> stats = new IntMap<>();
    /** Сглаженные значения по постройкам (ключ — building.id). */
    private final IntMap<BuildState> states = new IntMap<>();
    /** "Липкий" набор строк текущего выделения: (block.id << 13) | flowKey. */
    private final IntSet rowKeys = new IntSet();
    private final IntSeq sortBuffer = new IntSeq();
    private final IntSeq removeBuffer = new IntSeq();

    private final Seq<RowRef> rows = new Seq<>();
    private final Seq<HeaderRef> headers = new Seq<>();
    private final Seq<SummaryRef> summaries = new Seq<>();
    private final IntFloatMap sumCur = new IntFloatMap(), sumMax = new IntFloatMap();

    private final IntMap<Seq<Producer>> producers = new IntMap<>();
    private boolean producersDirty = true;

    private float alpha;

    private static class BlockStat{
        int count;
        final IntFloatMap cur = new IntFloatMap(), max = new IntFloatMap();

        void reset(){
            count = 0;
            cur.clear();
            max.clear();
        }
    }

    private static class BuildState{
        final IntFloatMap values = new IntFloatMap();
        long lastSeen;
        /** Последнее топливо/жидкость для фильтр-потребителей, чтобы значение плавно спадало, когда их нет. */
        @Nullable Item lastFilterItem;
        @Nullable Liquid lastFilterLiquid;
    }

    private static class RowRef{
        Block block;
        int flow;
        Label cur, max;
        Seq<Producer> reqs;
        Label[] reqLabels;
    }

    private static class HeaderRef{
        Block block;
        Label count;
    }

    private static class SummaryRef{
        int ck;
        Label cur, max;
    }

    private static class Producer{
        final Block block;
        final float rate, boost;

        Producer(Block block, float rate, float boost){
            this.block = block;
            this.rate = rate;
            this.boost = boost;
        }
    }

    public boolean isShown(){
        return visible;
    }

    public void hide(){
        visible = false;
        sessionActive = false;
    }

    public void build(Group parent){
        parent.fill(t -> {
            t.name = "production-analyzer";
            t.right().center();
            t.visible(() -> visible && state.isGame());

            t.table(Styles.black6, main -> {
                main.margin(12f);
                main.add(arc.Core.bundle.get("gl.ui.productionanalyzer.1")).padBottom(6f).row();
                main.image().growX().height(2f).color(Pal.accent).padBottom(8f).row();
                main.table(s -> summaryTable = s).growX().left().padBottom(4f).row();
                main.image().growX().height(2f).color(Pal.accent).padBottom(8f).row();

                main.table(h -> {
                    h.left();
                    h.add().width(colIcon);
                    h.add(arc.Core.bundle.get("gl.ui.productionanalyzer.2")).width(colName).left().get().setFontScale(0.85f);
                    headerLabel(h, arc.Core.bundle.get("gl.ui.productionanalyzer.3"), colVal);
                    headerLabel(h, "[lightgray]Max", colVal);
                    h.add(arc.Core.bundle.get("gl.ui.productionanalyzer.4")).width(colReq).left().padLeft(10f).get().setFontScale(0.85f);
                }).growX().row();

                main.image().growX().height(1f).color(Color.darkGray).padBottom(6f).row();

                paneCell = main.pane(p -> {
                    p.top().left();
                    contentTable = p;
                }).growX().scrollX(false).maxHeight(Core.graphics.getHeight() * 0.6f);

                paneCell.update(pane -> {
                    HoverScroll.update(pane);
                    float h = Core.graphics.getHeight() * 0.6f;
                    if(!Mathf.equal(paneCell.maxHeight(), h, 1f)){
                        paneCell.maxHeight(h);
                        pane.invalidateHierarchy();
                    }
                });
            }).width(panelWidth).touchable(Touchable.enabled);
        });

        Events.on(WorldLoadEvent.class, e -> {
            states.clear();
            stats.clear();
            rowKeys.clear();
            producersDirty = true;
            structureDirty = true;
        });
    }

    private static void headerLabel(Table t, String text, float width){
        Label l = t.add(text).width(width).get();
        l.setAlignment(Align.right);
        l.setFontScale(0.85f);
    }

    //region data

    public void updateStats(int x1, int y1, int x2, int y2){
        if(!sessionActive){
            //новое выделение — сбрасываем набор строк
            sessionActive = true;
            rowKeys.clear();
            structureDirty = true;
            lastLabelUpdate = 0;
        }
        visible = true;
        if(producersDirty) rebuildProducers();

        alpha = 1f - (float)Math.exp(-Time.delta / smoothTicks);
        long now = Time.millis();

        for(var st : stats.values()) st.reset();

        int minX = Math.max(Math.min(x1, x2), 0), maxX = Math.min(Math.max(x1, x2), world.width() - 1);
        int minY = Math.max(Math.min(y1, y2), 0), maxY = Math.min(Math.max(y1, y2), world.height() - 1);
        int area = (maxX - minX + 1) * (maxY - minY + 1);

        if(area > 0 && area <= Groups.build.size()){
            for(int x = minX; x <= maxX; x++){
                for(int y = minY; y <= maxY; y++){
                    Tile tile = world.tile(x, y);
                    //берём постройку только по её центральному тайлу — так же, как по tileX()/tileY()
                    if(tile != null && tile.build != null && tile.build.tile == tile) process(tile.build, now);
                }
            }
        }else if(area > 0){
            for(Building b : Groups.build){
                if(b.tileX() >= minX && b.tileX() <= maxX && b.tileY() >= minY && b.tileY() <= maxY) process(b, now);
            }
        }

        if(now - lastEvict > 1000){
            lastEvict = now;
            evictStates(now);
        }

        updateRowKeys();
        computeSummary();

        if(structureDirty){
            structureDirty = false;
            rebuildUI();
            lastLabelUpdate = 0;
        }

        if(now - lastLabelUpdate >= labelUpdateMs){
            lastLabelUpdate = now;
            updateLabels();
        }
    }

    private void process(Building b, long now){
        if(b.team != player.team()) return;

        BlockStat st = stats.get(b.block.id);
        if(st == null) stats.put(b.block.id, st = new BlockStat());

        BuildState bs = states.get(b.id);
        boolean fresh = bs == null || now - bs.lastSeen > stateKeepMs;
        if(bs == null) states.put(b.id, bs = new BuildState());
        if(fresh) bs.values.clear();
        bs.lastSeen = now;

        st.count++;
        calculate(b, st, bs);
    }

    private void evictStates(long now){
        removeBuffer.clear();
        for(var e : states.entries()){
            if(now - e.value.lastSeen > stateKeepMs) removeBuffer.add(e.key);
        }
        for(int i = 0; i < removeBuffer.size; i++) states.remove(removeBuffer.get(i));
    }

    /** Добавляет поток: сглаживает raw по постройке и прибавляет к статистике блока. max и raw — положительные величины. */
    private void flow(BlockStat st, BuildState bs, int flow, float max, float raw){
        float cur;
        float prev = bs.values.get(flow, Float.NaN);
        if(Float.isNaN(prev)){
            cur = raw;
        }else{
            cur = prev + (raw - prev) * alpha;
        }
        bs.values.put(flow, cur);

        st.max.increment(flow, 0f, max);
        st.cur.increment(flow, 0f, cur);
    }

    /** Поток для опционального потребителя: max учитываем, только если он реально используется. */
    private void optionalFlow(BlockStat st, BuildState bs, int flow, float max, float raw){
        boolean used = raw > eps || bs.values.get(flow, 0f) > eps;
        flow(st, bs, flow, used ? max : 0f, raw);
    }

    private void calculate(Building b, BlockStat st, BuildState bs){
        Block block = b.block;
        float ts = b.timeScale();
        float eff = b.efficiency;
        //множитель от атрибутов (AttributeCrafter и т.п.); уже входит в efficiency
        float scale = Math.max(b.efficiencyScale(), 0f);

        //--- ЭНЕРГИЯ ---
        if(b.power != null && block.consPower != null && !block.consPower.buffered){
            ConsumePower cp = block.consPower;
            float requested = cp.requestedPower(b);
            float max = Math.max(cp.usage, requested) * 60f * ts;
            float raw = b.shouldConsumePower ? requested * b.power.status * 60f * ts : 0f;
            flow(st, bs, powerIn, max, raw);
        }

        if(b instanceof PowerGenerator.GeneratorBuild gb && block instanceof PowerGenerator pg){
            float mult = b instanceof ConsumeGenerator.ConsumeGeneratorBuild cg ? cg.efficiencyMultiplier : 1f;
            float now = gb.getPowerProduction();
            //ThermalGenerator и т.п. могут давать больше номинала — тогда max = текущее
            float max = Math.max(pg.powerProduction * mult, now) * 60f * ts;
            flow(st, bs, powerOut, max, now * 60f * ts);
        }

        //--- ПОТРЕБЛЕНИЕ ---
        float period = itemPeriod(b);
        boolean binary = isBinaryItemUser(block);
        float itemAct, itemMaxAct;
        if(binary){
            itemAct = b instanceof NuclearReactor.NuclearReactorBuild && block instanceof NuclearReactor nr
                ? (b.enabled && b.items != null && b.items.has(nr.fuelItem) ? 1f : 0f)
                : (eff > 0f ? 1f : 0f);
            itemMaxAct = 1f;
        }else{
            itemAct = eff;
            itemMaxAct = scale;
        }
        float optAct = b.optionalEfficiency > 0f ? 1f : 0f;

        for(Consume cons : block.consumers){
            boolean opt = cons.optional;
            float gate = opt ? optAct : 1f;

            if(cons instanceof ConsumeItems ci){
                if(period <= 0f) continue;
                float mult = cons.multiplier.get(b);
                for(ItemStack stack : ci.items){
                    float base = stack.amount * mult * 60f / period * ts;
                    addInput(st, bs, opt, ck(kindItem, stack.item.id), base * itemMaxAct, base * itemAct * gate);
                }
            }else if(cons instanceof ConsumeItemFilter cf){
                if(period <= 0f) continue;
                Item item = cf.getConsumed(b);
                if(item != null) bs.lastFilterItem = item;
                else item = bs.lastFilterItem;
                if(item == null) continue;
                boolean has = b.items != null && b.items.has(item);
                float base = 60f / period * ts;
                addInput(st, bs, opt, ck(kindItem, item.id), base * itemMaxAct, has ? base * itemAct * gate : 0f);
            }else if(cons instanceof ConsumeItemDynamic cd){
                if(period <= 0f) continue;
                float mult = cons.multiplier.get(b);
                for(ItemStack stack : cd.items.get(b)){
                    float base = stack.amount * mult * 60f / period * ts;
                    addInput(st, bs, opt, ck(kindItem, stack.item.id), base * itemMaxAct, base * itemAct * gate);
                }
            }else if(cons instanceof ConsumeLiquid cl){
                float act = liquidActivity(b, cons, eff);
                if(act < 0f) continue;
                float base = cl.amount * cons.multiplier.get(b) * 60f * ts;
                addInput(st, bs, opt, ck(kindLiquid, cl.liquid.id), base * scale, base * act * gate);
            }else if(cons instanceof ConsumeLiquids cls){
                float act = liquidActivity(b, cons, eff);
                if(act < 0f) continue;
                float mult = cons.multiplier.get(b);
                for(LiquidStack stack : cls.liquids){
                    float base = stack.amount * mult * 60f * ts;
                    addInput(st, bs, opt, ck(kindLiquid, stack.liquid.id), base * scale, base * act * gate);
                }
            }else if(cons instanceof ConsumeLiquidFilter clf){
                float act = liquidActivity(b, cons, eff);
                if(act < 0f) continue;
                Liquid liquid = clf.getConsumed(b);
                if(liquid != null) bs.lastFilterLiquid = liquid;
                else liquid = bs.lastFilterLiquid;
                if(liquid == null) continue;
                float base = clf.amount * cons.multiplier.get(b) * 60f * ts;
                boolean has = clf.getConsumed(b) != null;
                addInput(st, bs, opt, ck(kindLiquid, liquid.id), base * scale, has ? base * act * gate : 0f);
            }else if(cons instanceof ConsumeLiquidsDynamic cld){
                float act = liquidActivity(b, cons, eff);
                if(act < 0f) continue;
                float mult = cons.multiplier.get(b);
                for(LiquidStack stack : cld.liquids.get(b)){
                    float base = stack.amount * mult * 60f * ts;
                    addInput(st, bs, opt, ck(kindLiquid, stack.liquid.id), base * scale, base * act * gate);
                }
            }
        }

        //--- ПРОИЗВОДСТВО ---
        if(b instanceof Drill.DrillBuild drill && block instanceof Drill d){
            if(drill.dominantItem != null && drill.dominantItems > 0){
                float boost = b.optionalEfficiency > 0f ? Mathf.lerp(1f, d.liquidBoostIntensity, b.optionalEfficiency) : 1f;
                float max = 60f / d.getDrillTime(drill.dominantItem) * drill.dominantItems * boost * ts;
                //lastDrillSpeed учитывает буст, прогрев, заполненность и питание — ровно как в игровой полоске
                flow(st, bs, ck(kindItem, drill.dominantItem.id), max, drill.lastDrillSpeed * 60f * ts);
            }
        }else if(b instanceof SolidPump.SolidPumpBuild sp && block instanceof SolidPump spb){
            //та же формула, что в SolidPump.updateTile (включает Fracker)
            float fraction = Math.max(sp.validTiles + sp.boost + (spb.attribute == null ? 0f : spb.attribute.env()), 0f);
            float max = spb.pumpAmount * fraction * 60f * ts;
            flow(st, bs, ck(kindLiquid, spb.result.id), max * scale, max * eff);
        }else if(b instanceof Pump.PumpBuild pump && block instanceof Pump p){
            if(pump.liquidDrop != null){
                float max = pump.amount * p.pumpAmount * 60f * ts;
                flow(st, bs, ck(kindLiquid, pump.liquidDrop.id), max * scale, max * eff);
            }
        }else if(block instanceof GenericCrafter gc){
            if(gc.outputItems != null){
                for(ItemStack stack : gc.outputItems){
                    float base = stack.amount * 60f / gc.craftTime * ts;
                    flow(st, bs, ck(kindItem, stack.item.id), base * scale, base * eff);
                }
            }
            if(gc.outputLiquids != null){
                //жидкость выдаётся непрерывно: amount в тик, не за крафт
                for(LiquidStack stack : gc.outputLiquids){
                    float base = stack.amount * 60f * ts;
                    flow(st, bs, ck(kindLiquid, stack.liquid.id), base * scale, base * eff);
                }
            }
        }else if(block instanceof Separator sep){
            float total = 0f;
            for(ItemStack stack : sep.results) total += stack.amount;
            if(total > 0f){
                for(ItemStack stack : sep.results){
                    float base = stack.amount / total * 60f / sep.craftTime * ts;
                    flow(st, bs, ck(kindItem, stack.item.id), base * scale, base * eff);
                }
            }
        }else if(block instanceof ConsumeGenerator cg && cg.outputLiquid != null && b instanceof ConsumeGenerator.ConsumeGeneratorBuild cgb){
            float base = cg.outputLiquid.amount * 60f * ts;
            flow(st, bs, ck(kindLiquid, cg.outputLiquid.liquid.id), base * cgb.efficiencyMultiplier, base * cgb.productionEfficiency);
        }
    }

    private void addInput(BlockStat st, BuildState bs, boolean optional, int ck, float max, float raw){
        if(optional) optionalFlow(st, bs, ck | inputBit, max, raw);
        else flow(st, bs, ck | inputBit, max, raw);
    }

    /** Активность жидкостного потребителя, или -1, если игра не списывает его автоматически. */
    private static float liquidActivity(Building b, Consume cons, float eff){
        if(cons.update) return eff;
        //реактор тратит охлаждение вручную, пропорционально нагреву (т.е. заполненности топливом)
        if(b instanceof NuclearReactor.NuclearReactorBuild nr) return nr.productionEfficiency;
        return -1f;
    }

    /** Время (в тиках), за которое блок один раз потребляет свои предметы; -1 если неизвестно. */
    private static float itemPeriod(Building b){
        Block block = b.block;
        if(block instanceof GenericCrafter g) return g.craftTime;
        if(block instanceof Separator s) return s.craftTime;
        if(block instanceof ConsumeGenerator g){
            float mult = b instanceof ConsumeGenerator.ConsumeGeneratorBuild cb ? cb.itemDurationMultiplier : 1f;
            return g.itemDuration * mult;
        }
        if(block instanceof NuclearReactor r) return r.itemDuration;
        if(block instanceof ImpactReactor r) return r.itemDuration;
        if(block instanceof Fracker f) return f.itemUseTime;
        if(block instanceof MendProjector m) return m.useTime;
        if(block instanceof OverdriveProjector o) return o.useTime;
        if(block instanceof RegenProjector r) return r.optionalUseTime;
        if(block instanceof ForceProjector f) return f.phaseUseTime;
        if(block instanceof Reconstructor r) return r.constructTime / Math.max(state.rules.unitBuildSpeed(b.team), 0.0001f);
        if(block instanceof UnitFactory uf && b instanceof UnitFactory.UnitFactoryBuild ub){
            if(ub.currentPlan < 0 || ub.currentPlan >= uf.plans.size) return -1f;
            return uf.plans.get(ub.currentPlan).time / Math.max(state.rules.unitBuildSpeed(b.team), 0.0001f);
        }
        return -1f;
    }

    /** Блоки, которые берут предметы по таймеру, пока работают (а не пропорционально efficiency). */
    private static boolean isBinaryItemUser(Block block){
        return block instanceof ConsumeGenerator || block instanceof NuclearReactor || block instanceof ImpactReactor
            || block instanceof MendProjector || block instanceof OverdriveProjector || block instanceof ForceProjector;
    }

    private void updateRowKeys(){
        //новые строки
        for(var e : stats.entries()){
            BlockStat st = e.value;
            if(st.count == 0) continue;
            int prefix = e.key << 13;
            for(var f : st.max.entries()){
                if(f.value > eps && rowKeys.add(prefix | f.key)) structureDirty = true;
            }
            for(var f : st.cur.entries()){
                if(f.value > eps && rowKeys.add(prefix | f.key)) structureDirty = true;
            }
        }

        //строки блоков, которых больше нет в выделении
        removeBuffer.clear();
        IntSet.IntSetIterator it = rowKeys.iterator();
        while(it.hasNext){
            int key = it.next();
            BlockStat st = stats.get(key >>> 13);
            if(st == null || st.count == 0) removeBuffer.add(key);
        }
        if(removeBuffer.size > 0){
            for(int i = 0; i < removeBuffer.size; i++) rowKeys.remove(removeBuffer.get(i));
            structureDirty = true;
        }
    }

    private void computeSummary(){
        sumCur.clear();
        sumMax.clear();
        IntSet.IntSetIterator it = rowKeys.iterator();
        while(it.hasNext){
            int key = it.next();
            BlockStat st = stats.get(key >>> 13);
            if(st == null) continue;
            int flow = key & flowMask;
            float sign = (flow & inputBit) != 0 ? -1f : 1f;
            int ck = flow & ~inputBit;
            sumCur.increment(ck, 0f, sign * st.cur.get(flow, 0f));
            sumMax.increment(ck, 0f, sign * st.max.get(flow, 0f));
        }
    }

    //endregion
    //region UI

    private void rebuildUI(){
        contentTable.clear();
        rows.clear();
        headers.clear();
        rebuildSummary();

        sortBuffer.clear();
        IntSet.IntSetIterator it = rowKeys.iterator();
        while(it.hasNext) sortBuffer.add(it.next());
        sortBuffer.sort();

        int i = 0;
        while(i < sortBuffer.size){
            int blockId = sortBuffer.get(i) >>> 13;
            int start = i;
            while(i < sortBuffer.size && (sortBuffer.get(i) >>> 13) == blockId) i++;
            int end = i;

            Block block = content.block(blockId);
            contentTable.table(Styles.black3, t -> {
                t.left().defaults().left();

                HeaderRef header = new HeaderRef();
                header.block = block;
                t.table(title -> {
                    title.left();
                    title.image(block.uiIcon).size(20f).padRight(4f);
                    title.add(block.localizedName).left();
                    header.count = title.add("").left().padLeft(4f).color(Color.lightGray).get();
                }).growX().padBottom(2f).row();
                headers.add(header);

                boolean dividerDone = false;
                for(int j = start; j < end; j++){
                    int flow = sortBuffer.get(j) & flowMask;
                    boolean input = (flow & inputBit) != 0;
                    if(input && !dividerDone){
                        dividerDone = true;
                        if(j > start) t.image().growX().height(1f).color(Color.darkGray).pad(2f).row();
                    }
                    addRow(t, block, flow);
                }
            }).growX().padBottom(6f).row();
        }
    }

    private void addRow(Table t, Block block, int flow){
        int ck = flow & ~inputBit;
        boolean input = (flow & inputBit) != 0;
        UnlockableContent c = contentOf(ck);

        RowRef ref = new RowRef();
        ref.block = block;
        ref.flow = flow;

        t.table(r -> {
            r.left();
            if(c != null) r.image(c.uiIcon).size(16f).padLeft(6f).width(colIcon - 6f);
            else r.image(Icon.power).color(Pal.power).size(16f).padLeft(6f).width(colIcon - 6f);

            Label name = r.add(c != null ? c.localizedName : arc.Core.bundle.get("gl.ui.productionanalyzer.5")).width(colName).left().padLeft(4f).get();
            name.setFontScale(0.85f);
            name.setEllipsis(true);

            ref.cur = valueLabel(r);
            ref.max = valueLabel(r);

            r.table(req -> {
                req.left();
                Seq<Producer> list = input ? producers.get(ck) : null;
                if(list == null || list.isEmpty()) return;
                ref.reqs = list;
                ref.reqLabels = new Label[list.size];
                for(int i = 0; i < list.size; i++){
                    Producer p = list.get(i);
                    req.image(p.block.uiIcon).size(14f).padRight(1f);
                    Label l = req.add("").left().padRight(6f).get();
                    l.setFontScale(0.7f);
                    ref.reqLabels[i] = l;
                }
            }).width(colReq).left().padLeft(10f);
        }).growX().height(24f).row();

        rows.add(ref);
    }

    private static Label valueLabel(Table r){
        Label l = r.add("").width(colVal).get();
        l.setAlignment(Align.right);
        return l;
    }

    private void rebuildSummary(){
        summaryTable.clear();
        summaries.clear();
        summaryTable.left().defaults().left();

        IntSeq keys = new IntSeq();
        for(var e : sumMax.entries()) keys.add(e.key);
        for(var e : sumCur.entries()) if(!sumMax.containsKey(e.key)) keys.add(e.key);
        keys.sort();

        int perRow = 4;
        for(int i = 0; i < keys.size; i++){
            int ck = keys.get(i);
            if(i > 0 && i % perRow == 0) summaryTable.row();

            SummaryRef ref = new SummaryRef();
            ref.ck = ck;
            UnlockableContent c = contentOf(ck);
            summaryTable.table(t -> {
                if(c != null) t.image(c.uiIcon).size(16f).padRight(2f);
                else t.image(Icon.power).color(Pal.power).size(16f).padRight(2f);
                ref.cur = t.add("").width(62f).get();
                ref.cur.setAlignment(Align.right);
                t.add("[gray]/").width(12f).center();
                ref.max = t.add("").width(62f).left().get();
            }).padRight(10f).padBottom(2f);
            summaries.add(ref);
        }
    }

    private void updateLabels(){
        for(HeaderRef h : headers){
            BlockStat st = stats.get(h.block.id);
            h.count.setText("x" + (st == null ? 0 : st.count));
        }

        for(RowRef r : rows){
            BlockStat st = stats.get(r.block.id);
            boolean input = (r.flow & inputBit) != 0;
            boolean power = (r.flow & ~inputBit) == powerOut;
            float sign = input ? -1f : 1f;
            float cur = st == null ? 0f : st.cur.get(r.flow, 0f);
            float max = st == null ? 0f : st.max.get(r.flow, 0f);

            r.cur.setText(format(sign * cur, power));
            r.max.setText(format(sign * max, power));

            if(r.reqLabels != null){
                for(int i = 0; i < r.reqLabels.length; i++){
                    Producer p = r.reqs.get(i);
                    float need = max / p.rate;
                    String text = Strings.fixed(need, 1);
                    if(p.boost > 1.001f) text += " [accent](" + Strings.fixed(need / p.boost, 1) + ")";
                    r.reqLabels[i].setText(text);
                }
            }
        }

        for(SummaryRef s : summaries){
            boolean power = s.ck == powerOut;
            s.cur.setText(format(sumCur.get(s.ck, 0f), power));
            s.max.setText(format(sumMax.get(s.ck, 0f), power));
        }
    }

    private static String format(float val, boolean power){
        float abs = Math.abs(val);
        String color;
        if(abs < (power ? 0.05f : 0.005f)) return "[gray]0";
        if(val > 0) color = power ? "[#f3e979]+" : "[green]+";
        else color = "[scarlet]";

        if(abs >= 1000f) return color + Strings.fixed(val / 1000f, 1) + "k";
        if(power) return color + Strings.fixed(val, abs >= 10f ? 0 : 1);
        return color + Strings.fixed(val, abs >= 100f ? 0 : abs >= 1f ? 1 : 2);
    }

    //endregion
    //region producers ("Required")

    /** Строит справочник "кто и с какой скоростью производит ресурс" по доступным на карте блокам. */
    private void rebuildProducers(){
        producersDirty = false;
        producers.clear();

        ObjectSet<Item> minable = new ObjectSet<>();
        ObjectSet<Liquid> pumpable = new ObjectSet<>();
        for(Block block : content.blocks()){
            if(!(block instanceof Floor floor)) continue;
            if(floor.itemDrop != null) minable.add(floor.itemDrop);
            if(floor.liquidDrop != null) pumpable.add(floor.liquidDrop);
        }

        for(Block block : content.blocks()){
            if(!block.isVisible() || !block.environmentBuildable() || !block.supportsEnv(state.rules.env)) continue;

            if(block instanceof Drill d){
                float boost = d.liquidBoostIntensity > 1f && d.findConsumer(c -> c.booster) != null ? d.liquidBoostIntensity : 1f;
                for(Item item : minable){
                    if(item.hardness > d.tier || (d.blockedItems != null && d.blockedItems.contains(item))) continue;
                    addProducer(ck(kindItem, item.id), block, 60f / d.getDrillTime(item) * d.size * d.size, boost);
                }
            }else if(block instanceof SolidPump sp){
                float base = sp.baseEfficiency > 0f ? sp.baseEfficiency : 1f;
                if(sp.result != null) addProducer(ck(kindLiquid, sp.result.id), block, sp.pumpAmount * base * 60f, 1f);
            }else if(block instanceof Pump p){
                for(Liquid liquid : pumpable){
                    addProducer(ck(kindLiquid, liquid.id), block, p.pumpAmount * p.size * p.size * 60f, 1f);
                }
            }else if(block instanceof GenericCrafter gc){
                if(gc.outputItems != null){
                    for(ItemStack s : gc.outputItems) addProducer(ck(kindItem, s.item.id), block, s.amount * 60f / gc.craftTime, 1f);
                }
                if(gc.outputLiquids != null){
                    for(LiquidStack s : gc.outputLiquids) addProducer(ck(kindLiquid, s.liquid.id), block, s.amount * 60f, 1f);
                }
            }else if(block instanceof Separator sep){
                float total = 0f;
                for(ItemStack s : sep.results) total += s.amount;
                for(ItemStack s : sep.results) addProducer(ck(kindItem, s.item.id), block, s.amount / total * 60f / sep.craftTime, 1f);
            }

            if(block instanceof ConsumeGenerator cg && cg.outputLiquid != null){
                addProducer(ck(kindLiquid, cg.outputLiquid.liquid.id), block, cg.outputLiquid.amount * 60f, 1f);
            }
            if(block instanceof PowerGenerator pg && pg.powerProduction > 0f){
                addProducer(powerOut, block, pg.powerProduction * 60f, 1f);
            }
        }

        for(var e : producers.entries()){
            Seq<Producer> list = e.value;
            list.sort(p -> p.block.id);
            if(list.size > maxProducers) list.truncate(maxProducers);
        }
    }

    private void addProducer(int ck, Block block, float rate, float boost){
        if(rate <= eps) return;
        Seq<Producer> list = producers.get(ck);
        if(list == null) producers.put(ck, list = new Seq<>());
        list.add(new Producer(block, rate, boost));
    }

    //endregion

    private static int ck(int kind, int id){
        return (kind << 10) | (id & 1023);
    }

    private static @Nullable UnlockableContent contentOf(int ck){
        int kind = (ck >> 10) & 3, id = ck & 1023;
        return switch(kind){
            case kindItem -> content.item(id);
            case kindLiquid -> content.liquid(id);
            default -> null;
        };
    }
}
