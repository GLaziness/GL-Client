package mindustry.client.fallen;

import arc.*;
import arc.math.*;
import arc.math.geom.*;
import arc.struct.*;
import arc.util.*;
import mindustry.client.ClientVars;
import mindustry.game.EventType.*;
import mindustry.game.*;
import mindustry.gen.*;
import mindustry.world.*;
import mindustry.world.blocks.distribution.ItemBridge;
import mindustry.world.blocks.power.*;
import mindustry.world.blocks.power.PowerNode.*;
import mindustry.world.consumers.ConsumePower;

import static mindustry.Vars.*;

/**
 * Подключение обесточенных/недостающих энергосетей к сетям с избытком энергии.
 *
 * Правила:
 * - соединяются только пары "сеть с дефицитом (нужно > производится)" + "сеть с избытком".
 *   Две сети с избытком никогда не соединяются, как и сети, уже связанные диодом;
 * - энергия, приходящая через диод, засчитывается в производство принимающей сети;
 * - выходные (и никуда не ведущие) фазовые мосты не считаются потребителями и не подключаются;
 * - связи добавляются по одной конфигом Integer: сервер при этом ничего не отвязывает,
 *   сеть не рвётся ни на тик, и у других клиентов не всплывает предупреждение о разрыве;
 * - с настройкой fixpowernooverload сети соединяются, только если объединённая сеть не уйдёт в дефицит;
 * - в постоянном режиме (и в разовом с настройкой fixpowerfreeslots), если у узла нет свободных слотов, сначала снимается одна его избыточная
 *   связь (та, без которой сеть остаётся связной), и только потом ставится новая. Если лишних связей нет,
 *   одну из построек узла сначала подхватывает соседний узел той же сети со свободным слотом - тогда связь
 *   узла с ней становится лишней, и дальше всё как выше.
 *
 * Сеть пересчитывается раз в секунду, если на карте что-то построили/сломали/перенастроили (и в разовом режиме),
 * иначе раз в 5 секунд. Конфиги уходят не чаще 3 раз в секунду через собственную очередь.
 */
public class PowerFixer{
    /** Постоянный режим (ПКМ по кнопке). */
    public static boolean continuous = Core.settings.getBool("fixpowercontinuous", false);
    /** Разовый проход (ЛКМ) ещё не закончился. */
    public static boolean oneShot = false;

    private static final float scanInterval = 60f, idleScanInterval = 60f * 5f, sendInterval = 20f;
    /** Сколько не трогать узел/постройку после конфига: ждём, пока сервер пришлёт изменения обратно. */
    private static final float cooldown = 120f;
    private static final float oneShotTimeout = 60f * 30f, echoTimeout = 60f;
    /** Больше этого - "сторона" связи считается магистралью, такую связь соседу не передаём. */
    private static final int sideLimit = 300;
    private static final int ratelimitReserve = 2;
    private static final float eps = 0.0001f;
    /** Запас производства над потреблением, который должен остаться после объединения (настройка fixpowernooverload). */
    private static final float overloadMargin = 0.1f;

    private static final Seq<LinkAction> queue = new Seq<>();
    /** Действие посреди цепочки шагов: ждём подтверждения от сервера связи соседа или снятия лишней связи. */
    private static @Nullable LinkAction current;
    private static final IntFloatMap cooldowns = new IntFloatMap();
    private static float scanTimer, sendTimer, oneShotStart;
    /** На карте что-то построили, сломали или перенастроили - пересчитать сети, не дожидаясь idleScanInterval. */
    private static boolean dirty = true;
    private static int linksAdded, linksRemoved, linksMoved;
    /** Статистика последнего планирования - для диагностики в чате. */
    private static int statDeficits, statDonors, statPairs, statOverload, statFull, statFullRedundant, statFullMovable;
    /** Минимальная нехватка запаса (энергии за тик) среди пар, отсечённых настройкой перегрузки. */
    private static float statMissing;
    /** Максимальная дальность лазера среди всех узлов в игре (PowerNode.maxRange учитывает только поставленные). */
    private static float maxLaser = -1f;

    private static final ObjectMap<PowerGraph, GridInfo> grids = new ObjectMap<>();
    /** GridInfo переиспользуются между проходами: одиночных сетей на карте тысячи. */
    private static final Seq<GridInfo> infoPool = new Seq<>();
    private static final ObjectMap<PowerGraph, LinkAction> best = new ObjectMap<>();
    private static final IntIntMap redundantCache = new IntIntMap();
    /** Для заполненного узла: какую его связь передать соседу (-1 - никакую) и какому соседу. */
    private static final IntIntMap moveLinkCache = new IntIntMap(), moveHelperCache = new IntIntMap();
    /** Нужные узлы без свободных слотов (для диагностики) и те из них, с которыми в этом проходе делать нечего. */
    private static final IntSet fullNodes = new IntSet(), fullDone = new IntSet();
    private static final IntSet side = new IntSet();
    private static final Seq<Building> nearby = new Seq<>(), helpers = new Seq<>();
    /** Только узлы своей команды: дальний поиск идёт по ним, а не по всем постройкам. Строится в collectGrids. */
    private static @Nullable QuadTree<Building> nodeTree;
    private static final Seq<Building> conns = new Seq<>();
    private static final Queue<Building> bfs = new Queue<>();
    /** Параметры текущего планирования. */
    private static boolean planRemoval, planNoOverload;

    /**
     * Мосты энергосети (связи, без которых она распадается) - итеративный алгоритм Тарьяна, O(постройки + связи)
     * на всю сеть разом вместо BFS на каждую связь. Номер вершины = порядок обхода.
     */
    private static final IntIntMap bridgeIndex = new IntIntMap();
    private static final IntSeq bridgeParent = new IntSeq(), bridgeLow = new IntSeq(), bridgeIter = new IntSeq(),
        bridgeAdjEnd = new IntSeq(), bridgeStack = new IntSeq();
    private static final Seq<Building> bridgeAdj = new Seq<>();

    private static class GridInfo{
        PowerGraph graph;
        /** Реальные цифры за тик: сколько сейчас вырабатывается и сколько сейчас запрашивается. */
        float produced, need;
        /** Потребление, как если бы все потребители работали на полную. */
        float nominalNeed;
        float diodeIn, battery, stored;
        /** Создаётся только для сетей с диодами. */
        @Nullable ObjectSet<PowerGraph> diodeLinked;

        void reset(PowerGraph graph){
            this.graph = graph;
            produced = need = nominalNeed = diodeIn = battery = stored = 0f;
            if(diodeLinked != null) diodeLinked.clear();
        }

        void linkDiode(PowerGraph other){
            if(diodeLinked == null) diodeLinked = new ObjectSet<>();
            diodeLinked.add(other);
        }

        boolean diodeLinked(PowerGraph other){
            return diodeLinked != null && diodeLinked.contains(other);
        }

        float supply(){
            return produced + diodeIn;
        }

        float surplus(){
            return supply() - need;
        }

        /**
         * Сеть нуждается в подключении: либо энергии реально не хватает на текущий запрос,
         * либо она мёртвая (ни выработки, ни заряда), но в ней есть потребители. Во втором случае текущий
         * запрос может быть нулевым (простаивающая турель или катапульта), поэтому смотрим на номинал.
         */
        boolean deficit(){
            if(nominalNeed <= eps) return false;
            boolean dead = supply() <= eps && stored <= eps;
            return dead || supply() + eps < need;
        }

        /** Донор: есть реальный избыток, а не "по номиналу" - иначе любая развитая база выглядит перегруженной. */
        boolean donor(){
            return !deficit() && surplus() > eps;
        }
    }

    private static class LinkAction{
        final int node, target;
        /** Лишняя связь узла, которую надо снять до подключения; -1 - не нужно. */
        int remove;
        /** Соседний узел той же сети, который сначала подхватит remove, чтобы связь node-remove стала лишней; -1 - не нужно. */
        int helper = -1;
        /** Время отправки снятия связи / связи соседа; -1 - ещё не отправлено. */
        float removedAt = -1f, helperAt = -1f;
        // только для выбора лучшего варианта при планировании
        float donorSurplus, dst2;

        LinkAction(int node, int target, int remove, float donorSurplus, float dst2){
            this.node = node;
            this.target = target;
            this.remove = remove;
            this.donorSurplus = donorSurplus;
            this.dst2 = dst2;
        }

        /** 0 - свободный слот, 1 - снять лишнюю связь, 2 - сначала передать связь соседу. */
        int cost(){
            return remove == -1 ? 0 : helper == -1 ? 1 : 2;
        }

        boolean betterThan(LinkAction o){
            if(cost() != o.cost()) return cost() < o.cost();
            if(!Mathf.equal(donorSurplus, o.donorSurplus)) return donorSurplus > o.donorSurplus;
            return dst2 < o.dst2;
        }
    }

    public static void init(){
        Events.run(Trigger.update, PowerFixer::update);
        Events.on(WorldLoadEvent.class, e -> {
            queue.clear();
            current = null;
            cooldowns.clear();
            oneShot = false;
            grids.clear();
            infoPool.clear();
            nodeTree = null;
            clearBridges();
            dirty = true;
        });
        Events.on(TileChangeEvent.class, e -> dirty = true);
        Events.on(ConfigEvent.class, e -> {
            if(e.tile != null && e.tile.power != null) dirty = true;
        });
    }

    /** ЛКМ: разовый проход, пока есть что подключать; связи снимает только с настройкой fixpowerfreeslots. */
    public static void runOnce(){
        if(oneShot) return;
        oneShot = true;
        oneShotStart = Time.time;
        linksAdded = linksRemoved = linksMoved = 0;
        scanTimer = scanInterval;
        dirty = true;
    }

    /** ПКМ: постоянный режим. */
    public static void toggleContinuous(){
        continuous = !continuous;
        Core.settings.put("fixpowercontinuous", continuous);
        scanTimer = scanInterval;
        dirty = true;
        if(!continuous && !oneShot){
            queue.clear();
            current = null;
        }
    }

    public static boolean active(){
        return continuous || oneShot;
    }

    private static void update(){
        if(!active() || state.isMenu() || player == null) return;

        if(oneShot && Time.time - oneShotStart > oneShotTimeout){
            finishOneShot();
            if(!continuous) return;
        }

        scanTimer += Time.delta;
        if(scanTimer >= (dirty || oneShot ? scanInterval : idleScanInterval)){
            scanTimer = 0f;
            dirty = false;
            plan(continuous || freeSlotsOnce());
            if(oneShot && queue.isEmpty() && current == null && !anyCooldown()){
                finishOneShot();
                if(!continuous) return;
            }
        }

        sendTimer = Math.min(sendTimer + Time.delta, sendInterval);
        if(sendTimer >= sendInterval && sendNext()){
            sendTimer = 0f;
        }
    }

    private static void finishOneShot(){
        oneShot = false;
        if(!continuous){
            queue.clear();
            current = null;
        }
        String text = "[accent]fixpower:[] " + arc.Core.bundle.format("gl.fd.fixpower.added", linksAdded) + (linksRemoved > 0 ? ", " + arc.Core.bundle.format("gl.fd.fixpower.removed", linksRemoved) : "")
            + (linksMoved > 0 ? ", " + arc.Core.bundle.format("gl.fd.fixpower.moved", linksMoved) : "");
        if(linksAdded == 0){
            // чтобы было видно, почему ничего не произошло
            text += "\n[lightgray]" + arc.Core.bundle.format("gl.fd.fixpower.stats", statDeficits, statDonors, statPairs);
            if(statOverload > 0){
                text += "\n" + arc.Core.bundle.format("gl.fd.fixpower.overload", statOverload, Strings.autoFixed(statMissing * 60f, 1));
            }
            if(statFull > 0){
                countFullDiagnostics();
                text += "\n" + arc.Core.bundle.format("gl.fd.fixpower.full", statFull, statFullRedundant, statFullMovable);
                if(statFullRedundant + statFullMovable > 0 && !freeSlotsOnce()) text += " (" + arc.Core.bundle.get("gl.fd.fixpower.enablefree") + ")";
            }
        }
        ui.chatfrag.addMsg(text);
    }

    /** Разовый подсчёт для сообщения: у скольких заполненных узлов есть лишняя связь или связь, которую можно передать соседу. */
    private static void countFullDiagnostics(){
        redundantCache.clear();
        moveLinkCache.clear();
        moveHelperCache.clear();
        clearBridges();
        statFullRedundant = statFullMovable = 0;

        IntSet.IntSetIterator it = fullNodes.iterator();
        while(it.hasNext){
            if(!(world.build(it.next()) instanceof PowerNodeBuild node)) continue;
            if(redundantLink(node) != -1){
                statFullRedundant++;
            }else{
                findMove(node);
                if(moveHelperCache.get(node.pos(), -1) != -1) statFullMovable++;
            }
        }
    }

    // ------------------------- Планирование -------------------------

    private static void plan(boolean allowRemoval){
        long start = Time.nanos();
        planInner(allowRemoval);
        Log.debug("fixpower: план за @ мс (дефицитов @, доноров @, пар @)", Time.millisSinceNanos(start), statDeficits, statDonors, statPairs);
    }

    private static void planInner(boolean allowRemoval){
        queue.clear();
        pruneCooldowns();

        Team team = player.team();
        collectGrids(team);

        statDeficits = statDonors = statPairs = statOverload = statFull = 0;
        statMissing = Float.MAX_VALUE;
        fullNodes.clear();
        int deficitSize = 0, donorSize = 0;
        for(GridInfo info : grids.values()){
            if(info.deficit()){
                statDeficits++;
                deficitSize += info.graph.all.size;
            }else if(info.donor()){
                statDonors++;
                donorSize += info.graph.all.size;
            }
        }
        if(statDeficits == 0 || statDonors == 0 || team.data().buildingTree == null) return;

        best.clear();
        redundantCache.clear();
        moveLinkCache.clear();
        moveHelperCache.clear();
        fullDone.clear();
        clearBridges();
        planRemoval = allowRemoval;
        planNoOverload = Core.settings.getBool("fixpowernooverload", true);

        // Обходим постройки той стороны (дефицит или доноры), где их меньше, и ищем рядом постройки другой стороны.
        // Обычно сети с дефицитом - это несколько обесточенных кусков, и обходить всю базу не нужно.
        boolean fromDeficit = deficitSize <= donorSize;
        float range = maxLaserRange() * tilesize;

        for(GridInfo g : grids.values()){
            if(fromDeficit ? !g.deficit() : !g.donor()) continue;
            Seq<Building> all = g.graph.all;

            for(int i = 0; i < all.size; i++){
                Building b = all.get(i);

                // 1) узлы другой стороны, чей лазер может дотянуться до b (и до которых может дотянуться b, если он узел).
                // Узел меряет дальность от центра до хитбокса цели, поэтому расширяем на половину размера постройки
                float r = range + b.block.size * tilesize / 2f;
                nearby.clear();
                nodeTree.intersect(b.x - r, b.y - r, r * 2f, r * 2f, nearby);
                for(Building o : nearby) consider(b, o, g, fromDeficit);

                // 2) если b - узел: остальные постройки другой стороны в радиусе его собственного лазера
                if(b instanceof PowerNodeBuild && b.block instanceof PowerNode nb){
                    float lr = nb.laserRange * tilesize;
                    nearby.clear();
                    // дальние узлы (beam-link) соединяются только между собой - для них хватает дерева узлов
                    (nb.sameBlockConnection ? nodeTree : team.data().buildingTree).intersect(b.x - lr, b.y - lr, lr * 2f, lr * 2f, nearby);
                    for(Building o : nearby){
                        if(!(o instanceof PowerNodeBuild) || nb.sameBlockConnection) consider(b, o, g, fromDeficit);
                    }
                }
            }
        }
        statFull = fullNodes.size;

        // По одному действию на каждую сеть с дефицитом; после применения сеть пересчитается заново
        for(LinkAction action : best.values()) queue.add(action);
        queue.sort(LinkAction::cost);
    }

    /** b - постройка обходимой стороны (сеть g), o - найденная рядом. Хотя бы одна из них - узел. */
    private static void consider(Building b, Building o, GridInfo g, boolean fromDeficit){
        if(o == b || o.power == null) return;
        GridInfo og = grids.get(o.power.graph);
        if(og == null || og == g || (fromDeficit ? !og.donor() : !og.deficit())) return;
        GridInfo deficit = fromDeficit ? g : og, donor = fromDeficit ? og : g;
        if(deficit.diodeLinked(donor.graph)) return;

        if(b instanceof PowerNodeBuild n) tryPair(n, o, deficit, donor);
        if(o instanceof PowerNodeBuild n) tryPair(n, b, deficit, donor);
    }

    /** Связь node -> other между сетью с дефицитом и донором: проверяем и, если она лучше найденной, запоминаем. */
    private static void tryPair(PowerNodeBuild node, Building other, GridInfo deficit, GridInfo donor){
        if(!(node.block instanceof PowerNode block) || onCooldown(node.pos()) || fullDone.contains(node.pos())) return;
        // linkValid проверяет sameBlockConnection только у node, а дальность цели-узла учитывает всегда:
        // без этого обычный узел "дотягивался" бы до beam-link за 500 клеток
        if(other.block instanceof PowerNode ob && ob.sameBlockConnection && ob != block) return;
        if(!other.block.connectedPower || !(other.block.outputsPower || other.block.consumesPower || other.block instanceof PowerNode)) return;
        if(isIdleBridge(other) || onCooldown(other.pos()) || node.power.links.contains(other.pos())) return;
        if(!block.linkValid(node, other, true) || PowerNode.insulated(node, other)) return;

        statPairs++;
        if(planNoOverload){
            float missing = missingHeadroom(deficit, donor);
            if(missing > 0f){
                statOverload++;
                statMissing = Math.min(statMissing, missing);
                return;
            }
        }

        int remove = -1, helper = -1;
        if(node.power.links.size >= block.maxNodes){
            fullNodes.add(node.pos());
            if(planRemoval){
                remove = redundantLink(node);
                if(remove == -1){
                    findMove(node);
                    remove = moveLinkCache.get(node.pos(), -1);
                    helper = moveHelperCache.get(node.pos(), -1);
                }
            }
            if(remove == -1){
                // остальные цели этого узла упрутся в то же самое
                fullDone.add(node.pos());
                return;
            }
        }

        LinkAction action = new LinkAction(node.pos(), other.pos(), remove, donor.surplus(), node.dst2(other));
        action.helper = helper;
        LinkAction prev = best.get(deficit.graph);
        if(prev == null || action.betterThan(prev)) best.put(deficit.graph, action);
    }

    private static float maxLaserRange(){
        if(maxLaser < 0f){
            maxLaser = PowerNode.maxRange;
            for(Block block : content.blocks()){
                // beam-link (500 клеток) соединяется только с такими же и ищется отдельно, иначе поиск охватывал бы всю карту
                if(block instanceof PowerNode node && !node.sameBlockConnection) maxLaser = Math.max(maxLaser, node.laserRange);
            }
        }
        return maxLaser;
    }

    private static void collectGrids(Team team){
        grids.clear();
        int used = 0;
        if(nodeTree == null) nodeTree = new QuadTree<>(new Rect(0, 0, world.unitWidth(), world.unitHeight()));
        nodeTree.clear();

        for(Building b : team.data().buildings){
            if(b instanceof PowerNodeBuild) nodeTree.insert(b);
            if(b.power == null || b.power.graph == null || grids.containsKey(b.power.graph)) continue;
            PowerGraph graph = b.power.graph;
            if(used == infoPool.size) infoPool.add(new GridInfo());
            GridInfo info = infoPool.get(used++);
            info.reset(graph);

            for(Building p : graph.producers){
                info.produced += p.getPowerProduction() * p.timeScale();
            }
            for(Building c : graph.consumers){
                ConsumePower cp = c.block.consPower;
                if(cp == null || isIdleBridge(c)) continue;
                float req = cp.requestedPower(c);
                info.need += req * c.timeScale();
                info.nominalNeed += (cp.buffered ? req : Math.max(cp.usage, req)) * c.timeScale();
            }
            info.battery = graph.getTotalBatteryCapacity();
            info.stored = graph.getBatteryStored();
            grids.put(graph, info);
        }

        // неиспользованные GridInfo не должны держать старые сети
        for(int i = used; i < infoPool.size; i++) infoPool.get(i).reset(null);

        // Диоды: такие сети не соединяем, а избыток источника засчитываем приёмнику
        // (диод работает только при аккумуляторах с обеих сторон)
        for(Building b : team.data().buildings){
            if(!(b instanceof PowerDiode.PowerDiodeBuild diode)) continue;
            Building back = diode.back(), front = diode.front();
            if(back == null || front == null || back.power == null || front.power == null) continue;
            GridInfo src = grids.get(back.power.graph), dst = grids.get(front.power.graph);
            if(src == null || dst == null || src == dst) continue;

            src.linkDiode(dst.graph);
            dst.linkDiode(src.graph);
            if(src.battery > 0f && dst.battery > 0f){
                dst.diodeIn += Math.max(0f, src.produced - src.need);
            }
        }
    }

    /**
     * Настройка "не подключать при перегрузке": сеть после объединения должна производить хотя бы
     * на {@link #overloadMargin} больше, чем тратит. Например, после взрыва реактора вручную отключённые
     * заводы не вернутся в сеть, пока у неё не появится запас, чтобы их потянуть.
     */
    private static float missingHeadroom(GridInfo deficit, GridInfo donor){
        // донор - по тому, что тратит сейчас; подключаемый кусок - по номиналу, он ведь может заработать в полную силу
        float produced = deficit.supply() + donor.supply();
        float need = deficit.nominalNeed + donor.need;
        return need * (1f + overloadMargin) - produced;
    }

    /** Настройка: снимать лишние связи ради свободного слота и в разовом режиме (в постоянном - всегда). */
    private static boolean freeSlotsOnce(){
        return Core.settings.getBool("fixpowerfreeslots", false);
    }

    /** Выходной или никуда не ведущий мост: работает и без энергии, подключать не нужно. */
    private static boolean isIdleBridge(Building b){
        return b instanceof ItemBridge.ItemBridgeBuild bridge && !((ItemBridge)b.block).linkValid(b.tile, world.tile(bridge.link));
    }

    /** Связь узла, без которой сеть остаётся связной; предпочитаем петли между узлами. -1 - такой нет. */
    private static int redundantLink(PowerNodeBuild node){
        int cached = redundantCache.get(node.pos(), -2);
        if(cached != -2) return cached;

        int found = -1;
        for(int pass = 0; pass < 2 && found == -1; pass++){
            for(int i = 0; i < node.power.links.size; i++){
                int pos = node.power.links.get(i);
                Building other = world.build(pos);
                if(other == null || other.power == null || onCooldown(pos)) continue;
                if((pass == 0) != (other.block instanceof PowerNode)) continue;
                if(connectedWithout(node, other)){
                    found = pos;
                    break;
                }
            }
        }

        redundantCache.put(node.pos(), found);
        return found;
    }

    /**
     * Проведут ли постройки ток, просто касаясь друг друга (то же условие, что в Building.getPowerConnections).
     * Не проводят только два "чистых" потребителя; узлы, генераторы и аккумуляторы проводят с кем угодно.
     */
    private static boolean conductsByContact(Building a, Building b){
        return a.proximity.contains(b) && a.team == b.team
            && !(a.block.consumesPower && b.block.consumesPower && !a.block.outputsPower && !b.block.outputsPower
                && !a.block.conductivePower && !b.block.conductivePower)
            && a.conductsTo(b) && b.conductsTo(a);
    }

    /** Есть ли путь между a и b по энергосети, если убрать лазерную связь a-b. */
    private static boolean connectedWithout(Building a, Building b){
        // лазер между постройками, которые и так проводят вплотную, - чистый дубль
        // (getPowerConnections при лазере касание не возвращает, поэтому для Тарьяна это одно ребро)
        return conductsByContact(a, b) || !isBridge(a, b);
    }

    private static void clearBridges(){
        bridgeIndex.clear();
        bridgeParent.clear();
        bridgeLow.clear();
        bridgeIter.clear();
        bridgeAdjEnd.clear();
        bridgeAdj.clear();
    }

    /** Является ли ребро a-b мостом. Сеть a считается при первом обращении и кэшируется до clearBridges(). */
    private static boolean isBridge(Building a, Building b){
        if(!bridgeIndex.containsKey(a.pos())) computeBridges(a);
        int ia = bridgeIndex.get(a.pos(), -1), ib = bridgeIndex.get(b.pos(), -1);
        if(ib == -1) return true;
        // мостом может быть только ребро дерева обхода, у которого нижняя вершина не достаёт обратным ребром выше себя
        return (bridgeParent.get(ib) == ia && bridgeLow.get(ib) > ia) || (bridgeParent.get(ia) == ib && bridgeLow.get(ia) > ib);
    }

    private static int discover(Building b, int parent){
        int idx = bridgeParent.size;
        bridgeIndex.put(b.pos(), idx);
        bridgeParent.add(parent);
        bridgeLow.add(idx);
        bridgeIter.add(bridgeAdj.size);
        b.getPowerConnections(conns);
        bridgeAdj.addAll(conns);
        bridgeAdjEnd.add(bridgeAdj.size);
        return idx;
    }

    /** Итеративный DFS (рекурсия на большой сети переполнила бы стек). */
    private static void computeBridges(Building root){
        bridgeStack.clear();
        bridgeStack.add(discover(root, -1));

        while(!bridgeStack.isEmpty()){
            int v = bridgeStack.peek();
            int it = bridgeIter.get(v);
            if(it < bridgeAdjEnd.get(v)){
                bridgeIter.set(v, it + 1);
                Building next = bridgeAdj.get(it);
                int w = bridgeIndex.get(next.pos(), -1);
                if(w == -1){
                    bridgeStack.add(discover(next, v));
                }else if(w != bridgeParent.get(v) && w < bridgeLow.get(v)){
                    bridgeLow.set(v, w);
                }
            }else{
                bridgeStack.pop();
                int p = bridgeParent.get(v);
                if(p != -1 && bridgeLow.get(v) < bridgeLow.get(p)) bridgeLow.set(p, bridgeLow.get(v));
            }
        }
    }

    /**
     * У заполненного узла без лишних связей ищем связь node-C, которую может подхватить сосед M:
     * узел той же сети со свободным слотом, дотягивается до C и стоит не "за" C. Тогда после связи M-C
     * связь node-C станет лишней, и слот освободится. Результат - в moveLinkCache/moveHelperCache.
     */
    private static void findMove(PowerNodeBuild node){
        if(moveLinkCache.containsKey(node.pos())) return;
        moveLinkCache.put(node.pos(), -1);
        moveHelperCache.put(node.pos(), -1);

        for(int i = 0; i < node.power.links.size; i++){
            int pos = node.power.links.get(i);
            Building c = world.build(pos);
            if(c == null || c.power == null || onCooldown(pos)) continue;

            int helper = findHelper(node, c);
            if(helper != -1){
                moveLinkCache.put(node.pos(), pos);
                moveHelperCache.put(node.pos(), helper);
                return;
            }
        }
    }

    /** Узел, который может взять на себя связь node-c; -1 - такого нет. */
    private static int findHelper(PowerNodeBuild node, Building c){
        if(!collectSide(c, node)) return -1;

        if(nodeTree == null) return -1;
        float range = maxLaserRange() * tilesize;
        helpers.clear();
        nodeTree.intersect(c.x - range, c.y - range, range * 2f, range * 2f, helpers);

        for(Building h : helpers){
            if(canHelp(node, c, h)) return h.pos();
        }
        return -1;
    }

    /** Может ли h подхватить c вместо node. side должен быть заполнен collectSide(c, node). */
    private static boolean canHelp(PowerNodeBuild node, Building c, @Nullable Building h){
        if(!(h instanceof PowerNodeBuild helper) || !(h.block instanceof PowerNode hblock) || h == node) return false;
        // сосед из той же сети и не "за" c - иначе новая связь не даст обходного пути
        if(helper.power.graph != node.power.graph || side.contains(h.pos()) || onCooldown(h.pos())) return false;
        if(helper.power.links.size >= hblock.maxNodes || helper.power.links.contains(c.pos())) return false;
        return hblock.linkValid(helper, c, true) && !PowerNode.insulated(helper, c);
    }

    /**
     * Собирает в side всё, что останется с c, если убрать связь node-c. false - связь не "мост"
     * (с c всё равно доходим до node) или сторона больше sideLimit (магистраль, такое не переносим).
     */
    private static boolean collectSide(Building c, Building node){
        if(conductsByContact(node, c)) return false;

        side.clear();
        bfs.clear();
        side.add(c.pos());
        bfs.addLast(c);

        while(!bfs.isEmpty()){
            Building cur = bfs.removeFirst();
            cur.getPowerConnections(conns);
            for(int i = 0; i < conns.size; i++){
                Building next = conns.get(i);
                if((cur == c && next == node) || (cur == node && next == c)) continue;
                if(next == node) return false;
                if(side.add(next.pos())){
                    if(side.size > sideLimit) return false;
                    bfs.addLast(next);
                }
            }
        }
        return true;
    }

    // ------------------------- Отправка -------------------------

    private static boolean sendNext(){
        if(net.client() && ClientVars.ratelimitRemaining <= ratelimitReserve) return false;

        // Цепочка шагов одного действия: [сосед подхватывает постройку] -> [снять ставшую лишней связь] -> [подключить].
        // Каждый следующий шаг - только после того, как сервер подтвердил предыдущий.
        if(current != null){
            LinkAction action = current;
            if(action.removedAt >= 0f){
                // ждём, пока сервер подтвердит снятие связи, иначе узел ещё выглядит заполненным
                Building node = world.build(action.node);
                if(node != null && node.power != null && node.power.links.contains(action.remove)){
                    if(Time.time - action.removedAt < echoTimeout) return false;
                    current = null;
                }else{
                    current = null;
                    action.remove = -1;
                    if(validate(action)){
                        link(action);
                        return true;
                    }
                }
            }else{
                // ждём, пока сервер подтвердит связь соседа, иначе связь узла ещё не лишняя
                Building helper = world.build(action.helper);
                if(helper != null && helper.power != null && !helper.power.links.contains(action.remove)){
                    if(Time.time - action.helperAt < echoTimeout) return false;
                    current = null;
                }else{
                    current = null;
                    action.helper = -1;
                    if(validate(action)){
                        sendRemoval(action);
                        return true;
                    }
                }
            }
        }

        while(!queue.isEmpty()){
            LinkAction action = queue.remove(0);
            if(!validate(action)) continue;

            if(action.helper != -1){
                // связь соседа - простое добавление, сеть от него не рвётся
                Call.tileConfig(player, world.build(action.helper), action.remove);
                setCooldown(action.helper);
                setCooldown(action.remove);
                linksMoved++;
                action.helperAt = Time.time;
                current = action;
            }else if(action.remove != -1){
                sendRemoval(action);
            }else{
                link(action);
            }
            return true;
        }
        return false;
    }

    /** Снимаем лишнюю связь отдельным действием, новую ставим следующим. */
    private static void sendRemoval(LinkAction action){
        Call.tileConfig(player, world.build(action.node), action.remove);
        setCooldown(action.remove);
        linksRemoved++;
        action.removedAt = Time.time;
        current = action;
    }

    private static void link(LinkAction action){
        // Integer - это переключатель: validate уже проверил, что связи нет, иначе мы бы её сняли
        Call.tileConfig(player, world.build(action.node), action.target);
        setCooldown(action.node);
        setCooldown(action.target);
        linksAdded++;
    }

    /** Повторная проверка перед отправкой: с момента планирования мир мог измениться. */
    private static boolean validate(LinkAction action){
        Building nb = world.build(action.node), tb = world.build(action.target);
        if(!(nb instanceof PowerNodeBuild) || !(nb.block instanceof PowerNode block) || tb == null || tb.power == null) return false;
        if(nb.team != player.team() || tb.team != nb.team) return false;
        if(nb.power.graph == tb.power.graph || nb.power.links.contains(action.target)) return false;

        if(action.helper != -1){
            // связь node-remove станет лишней только после связи соседа - проверяем, что сосед её ещё может взять
            Building rb = world.build(action.remove);
            if(rb == null || !nb.power.links.contains(action.remove) || !collectSide(rb, nb)
                || !canHelp((PowerNodeBuild)nb, rb, world.build(action.helper))) return false;
        }else if(action.remove != -1){
            Building rb = world.build(action.remove);
            // мосты с момента планирования могли измениться - считаем заново
            clearBridges();
            if(rb == null || !nb.power.links.contains(action.remove) || !connectedWithout(nb, rb)) return false;
        }else if(nb.power.links.size >= block.maxNodes){
            return false;
        }

        return block.linkValid(nb, tb, true) && !PowerNode.insulated(nb, tb);
    }

    // ------------------------- Кулдауны -------------------------

    private static void setCooldown(int pos){
        cooldowns.put(pos, Time.time + cooldown);
    }

    private static boolean onCooldown(int pos){
        return cooldowns.get(pos, 0f) > Time.time;
    }

    private static boolean anyCooldown(){
        return cooldowns.size > 0;
    }

    private static void pruneCooldowns(){
        var it = cooldowns.entries();
        while(it.hasNext()){
            if(it.next().value <= Time.time) it.remove();
        }
    }
}
