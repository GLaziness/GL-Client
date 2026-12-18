package mindustry.client.fallen;

import arc.Core;
import arc.Events;
import arc.math.geom.Vec2;
import arc.struct.IntSeq;
import arc.struct.Seq;
import arc.util.Interval;
import arc.util.Log;
import mindustry.Vars;
import mindustry.ai.ItemUnitStance;
import mindustry.ai.UnitCommand;
import mindustry.ai.UnitStance;
import mindustry.ai.types.CommandAI;
import mindustry.game.EventType;
import mindustry.gen.Call;
import mindustry.gen.Groups;
import mindustry.gen.Unit;
import mindustry.type.Item;

import static mindustry.Vars.player;

/**
 * Очередь отправки команд юнитам на весь клиент.
 *
 * === Зачем ===
 * ClientVars.configs - очередь конфигов БЛОКОВ (ConfigRequest), юнит-команды в неё не попадали
 * никогда: MinersFDAI и остальные звали Call.* напрямую, и пакет уходил в том же кадре. Здесь
 * своя очередь именно для приказов юнита - со своими приоритетами и своим лимитом пакетов за тик,
 * чтобы не отнимать ratelimitRemaining у блочных конфигов.
 *
 * === Единица хранения ===
 * Order - набор из максимум пяти пакетов, приводящих группу юнитов в конечное состояние:
 * команда, сброс прежней руды (mineAuto), стенс, целевая руда, точка движения. Один экземпляр
 * Order описывает весь батч, поэтому батч уходит одним-тремя пакетами, а не по пакету на юнита.
 *
 * Перед отправкой каждый юнит сверяется с состоянием его CommandAI, и лишние пакеты выкидываются:
 * не меняем команду, которая уже стоит; не включаем mineAuto, который уже включён; не ставим руду,
 * которая уже выбрана и без посторонних; не шлём точку, куда юнит уже летит.
 *
 * === Приоритеты ===
 * PANIC уходит раньше NORMAL. Если для юнита уже стоит приказ с приоритетом ВЫШЕ, новый приказ его
 * не получает (квоты не перебивают отход из-под огня). Если стоит приказ с приоритетом НИЖЕ или
 * равным - юнит из него вынимается (отход отменяет ещё не отправленный перевод на руду).
 *
 * === Лимит ===
 * packetsPerTick - сколько пакетов Call.* отдаём за тик. Приказу, которому не хватает бюджета,
 * дают подождать; но если в этом тике ещё ничего не отправлено, приказ уходит целиком даже сверх
 * лимита - иначе батч из четырёх пакетов при rate=2 не отправился бы никогда.
 *
 * onSent вызывается в момент фактической отправки, а не постановки в очередь: lastAiCommand и
 * assignedAt должны отражать реально отправленную команду, иначе липкость (minAssignmentTime)
 * считает вслепую, а учёт stuck-юнитов врёт.
 */
public class UnitCommandQueue {
    /** Плановый приказ: перераспределение квот, ассист, починка, освобождение юнитов. */
    public static final int NORMAL = 0;
    /** Экстренный приказ: отход из-под огня, парковка. Идёт первым и вытесняет NORMAL того же юнита. */
    public static final int PANIC = 10;

    /** Сколько пакетов Call.* отправлять за тик. 0 или меньше - отправлять сразу, без ограничения. */
    public static int packetsPerTick = Core.settings.getInt("fd-cmdq-rate", 2);

    /** Тиков, которые приказ может ждать в очереди, прежде чем потерять смысл и быть выброшенным. */
    private static final int MAX_AGE_TICKS = 300;
    /** Не чаще этого интервала (тиков) сообщаем о выброшенных приказах. */
    private static final int WARN_INTERVAL = 60 * 10;
    /** Считаем юнит уже летящим в точку, если она в этом радиусе (пиксели). */
    private static final float SAME_TARGET_DIST = 2f;

    /** Приказ для группы юнитов. Все поля опциональны: непоставленное не отправляется. */
    public static class Order {
        /** Call.setUnitCommand. */
        public UnitCommand command;
        /** Call.setUnitStance(stance, true). Для руды это НЕ mineAuto - сброс вставляет очередь. */
        public UnitStance stance;
        /** Call.setUnitStance(ItemUnitStance.getByItem(item), true). */
        public Item item;
        /** Call.commandUnits(..., moveTarget, false, true). */
        public Vec2 moveTarget;
        public int priority = NORMAL;
        /** Запускается один раз: после фактической отправки либо когда отправлять уже нечего. */
        public Runnable onSent;

        public Order command(UnitCommand c) {
            command = c;
            return this;
        }

        public Order stance(UnitStance s) {
            stance = s;
            return this;
        }

        public Order item(Item i) {
            item = i;
            return this;
        }

        public Order move(Vec2 p) {
            moveTarget = p;
            return this;
        }

        public Order priority(int p) {
            priority = p;
            return this;
        }

        public Order onSent(Runnable r) {
            onSent = r;
            return this;
        }
    }

    private static class Pending {
        final Order order;
        final IntSeq ids = new IntSeq();
        /** Тиков в очереди. */
        int age;
        /** Номер постановки - для FIFO внутри одного приоритета. */
        long seq;

        Pending(Order order, IntSeq ids) {
            this.order = order;
            this.ids.addAll(ids);
            this.seq = nextSeq++;
        }
    }

    private static final Seq<Pending> queue = new Seq<>(false);
    private static final Object lock = new Object();
    private static long nextSeq;
    private static final Interval warnTimer = new Interval();

    // Scratch-списки плана: пересобираются на каждый приказ, аллокации ни к чему.
    private static final IntSeq pCommand = new IntSeq();
    private static final IntSeq pReset = new IntSeq();
    private static final IntSeq pStance = new IntSeq();
    private static final IntSeq pItem = new IntSeq();
    private static final IntSeq pMove = new IntSeq();
    private static final IntSeq scratch = new IntSeq();
    private static int packets;
    private static int debt;

    public static void init() {
        Events.on(EventType.WorldLoadEvent.class, e -> clear());
    }

    /**
     * Ставит приказ в очередь.
     *
     * @param ids юниты батча; часть могла быть отброшена как уже занятая более важным приказом
     */
    public static void enqueue(Order order, IntSeq ids) {
        if (order == null || ids == null || ids.size == 0) return;

        synchronized (lock) {
            IntSeq want = new IntSeq();
            want.addAll(ids);

            // 1. Юниты, уже ждущие более важный приказ, из нового приказа выпадают.
            for (int i = 0; i < queue.size; i++) {
                Pending p = queue.get(i);
                if (p.order.priority > order.priority) subtract(want, p.ids);
            }
            if (want.size == 0) return;

            // 2. Из приказов не важнее нового эти юниты вынимаются - новый их заменяет.
            for (int i = 0; i < queue.size; ) {
                Pending p = queue.get(i);
                if (p.order.priority <= order.priority) {
                    subtract(p.ids, want);
                    if (p.ids.size == 0) {
                        queue.remove(i);
                        continue;
                    }
                }
                i++;
            }

            queue.add(new Pending(order, want));
        }
    }

    public static void enqueue(Order order, int[] ids) {
        if (ids == null) return;
        IntSeq copy = new IntSeq();
        for (int id : ids) copy.add(id);
        enqueue(order, copy);
    }

    /** ids <- ids минус other. */
    private static void subtract(IntSeq ids, IntSeq other) {
        if (ids.size == 0 || other.size == 0) return;
        scratch.clear();
        scratch.addAll(ids);
        ids.clear();
        for (int i = 0; i < scratch.size; i++) {
            if (!other.contains(scratch.get(i))) ids.add(scratch.get(i));
        }
    }

    /** Дренируется раз в тик из Client.update(), вслед за configs. */
    public static void update() {
        synchronized (lock) {
            if (packetsPerTick <= 0) debt = 0;
            if (queue.size == 0) {
                if (debt > 0) debt = Math.max(0, debt - packetsPerTick);
                return;
            }
            if (Vars.state.isMenu() || player == null) {
                clear();
                return;
            }

            int dropped = 0;
            boolean unlimited = packetsPerTick <= 0;
            int budget = unlimited ? Integer.MAX_VALUE : packetsPerTick - debt;
            debt = 0;
            boolean sentThisTick = false;

            queue.sort((a, b) -> a.order.priority != b.order.priority
                    ? Integer.compare(b.order.priority, a.order.priority)
                    : Long.compare(a.seq, b.seq));

            for (int i = 0; i < queue.size; ) {
                Pending p = queue.get(i);

                if (++p.age > MAX_AGE_TICKS) {
                    dropped += p.ids.size;
                    queue.remove(i);
                    continue;
                }

                plan(p);

                if (packets == 0) {
                    if (p.order.onSent != null) p.order.onSent.run();
                    queue.remove(i);
                    continue;
                }

                // Если с прошлых тиков остался долг (budget <= 0) или бюджет на этот тик уже исчерпан — ждём.
                if (!unlimited && (budget <= 0 || (packets > budget && sentThisTick))) break;

                send(p.order);
                sentThisTick = true;
                budget -= packets;

                if (p.order.onSent != null) p.order.onSent.run();
                queue.remove(i);
            }

            if (!unlimited && budget < 0) {
                debt = Math.min(-budget, Math.max(packetsPerTick * 5, 5));
            }

            if (dropped > 0 && warnTimer.get(WARN_INTERVAL)) {
                Log.warn("[UnitCommandQueue] приказы устарели, юнитов: " + dropped
                        + ", packetsPerTick=" + packetsPerTick);
            }
        }
    }

    /**
     * Разкладывает ids приказа по пакетам с учётом фактического состояния юнитов.
     * Итог - pCommand/pReset/pStance/pItem/pMove и packets (число непустых списков).
     */
    private static void plan(Pending p) {
        Order o = p.order;
        pCommand.clear();
        pReset.clear();
        pStance.clear();
        pItem.clear();
        pMove.clear();
        packets = 0;

        for (int i = 0; i < p.ids.size; i++) {
            int id = p.ids.get(i);
            Unit u = Groups.unit.getByID(id);
            if (u == null || !u.isValid() || u.team != player.team() || !u.isCommandable()) continue;
            if (!(u.controller() instanceof CommandAI cai)) continue;

            boolean changeCommand = o.command != null && cai.currentCommand() != o.command;
            if (changeCommand) pCommand.add(id);

            if (o.item != null) {
                // Стенсы руд не взаимоисключающие, поэтому смена руды требует сброса через mineAuto.
                // Без посторонних руд сбрасывать нечего - хватает самой руды.
                boolean otherOre = hasOtherItemStance(cai, o.item);
                if (otherOre) pReset.add(id);
                if (otherOre || !cai.hasStance(ItemUnitStance.getByItem(o.item))) pItem.add(id);
            }

            if (o.stance != null && !cai.hasStance(o.stance)) pStance.add(id);

            if (o.moveTarget != null) {
                // Смена команды могла сбросить targetPos, поэтому при смене команды точку шлём всегда.
                boolean alreadyMoving = !changeCommand
                        && cai.currentCommand() == UnitCommand.moveCommand
                        && cai.targetPos != null
                        && cai.targetPos.epsilonEquals(o.moveTarget, SAME_TARGET_DIST);
                if (!alreadyMoving) pMove.add(id);
            }
        }

        if (pCommand.size > 0) packets++;
        if (pReset.size > 0) packets++;
        if (pStance.size > 0) packets++;
        if (pItem.size > 0) packets++;
        if (pMove.size > 0) packets++;
    }

    /**
     * Порядок важен: команда, затем mineAuto как сброс прежней руды, затем сама руда,
     * затем точка движения.
     */
    private static void send(Order o) {
        if (pCommand.size > 0) Call.setUnitCommand(player, pCommand.toArray(), o.command);
        if (pReset.size > 0) Call.setUnitStance(player, pReset.toArray(), UnitStance.mineAuto, true);
        if (pStance.size > 0) Call.setUnitStance(player, pStance.toArray(), o.stance, true);
        if (pItem.size > 0) Call.setUnitStance(player, pItem.toArray(), ItemUnitStance.getByItem(o.item), true);
        if (pMove.size > 0) Call.commandUnits(player, pMove.toArray(), null, null, o.moveTarget, false, true);
    }

    private static boolean hasOtherItemStance(CommandAI cai, Item except) {
        Seq<ItemUnitStance> all = ItemUnitStance.all();
        for (int i = 0; i < all.size; i++) {
            ItemUnitStance s = all.get(i);
            if (s.item != except && cai.hasStance(s)) return true;
        }
        return false;
    }

    public static int size() {
        synchronized (lock) {
            return queue.size;
        }
    }

    public static boolean isEmpty() {
        synchronized (lock) {
            return queue.size == 0;
        }
    }

    public static void clear() {
        synchronized (lock) {
            queue.clear();
            debt = 0;
        }
    }
}
