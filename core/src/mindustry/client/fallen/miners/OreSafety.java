package mindustry.client.fallen.miners;

import arc.Core;
import arc.math.Mathf;
import arc.math.geom.Vec2;
import arc.struct.FloatSeq;
import arc.struct.IntSeq;
import arc.struct.ObjectMap;
import arc.struct.Seq;
import arc.util.Log;
import arc.util.Nullable;
import mindustry.Vars;
import mindustry.gen.Building;
import mindustry.gen.Groups;
import mindustry.gen.Unit;
import mindustry.type.Item;
import mindustry.world.Tile;
import mindustry.world.blocks.defense.turrets.Turret;

import static mindustry.Vars.player;

// === Карта рудных жил + защита майнеров от вражеских пушек ===
// При загрузке карты один раз сканируем все тайлы и собираем "жилы" -
// связные области одного ресурса (flood fill по drop() тайла).
// Каждый цикл ИИ обновляем угрозу: пушка врага = турель в радиусе её стрельбы.
// Жилы (freeTiles/threatened) используют другие ИИ - PolyMinerAI в клиенте.
// Ресурс участвует в квотах MinersFDAI, если у какого-то ядра есть руда, которую найдёт ванильный
// MinerAI (ближайший к ядру тайл без постройки). При включённой защите этот тайл и прямой путь
// ядро -> тайл ещё и не должны проходить через зону огня.

public class OreSafety {

    /** Жила одного ресурса: связный набор тайлов с одинаковым drop(). */
    public static class Cluster {
        public Item item;
        /** Центр жилы в мировых пикселях. */
        public float x, y;
        /** Всего тайлов в жиле. */
        public int tiles;
        /** Есть образцы под огнём врага. */
        public boolean threatened;
        /** Есть свободные (не занятые постройками) образцы. */
        public boolean freeTiles;
        /** Точки-образцы для проверок (тайловые координаты). */
        int[] sampleX, sampleY;
    }

    /** Запас от края радиуса пушки, чтобы юнит не висел на самой границе огня (3 тайла). */
    //public static float turretSafeRadius = Core.settings.getFloat("MAI_tM", 3f);
    public static float turretSafeRadius = Core.settings.getFloat("fdmai-turrad", 3f);
    public static float spawnSafeRadius = Core.settings.getFloat("fdmai-spawnrad", 10f);

    /** Максимум точек-образцов на жилу. */
    private static final int MAX_SAMPLES = 28;
    /** Шаг проверки линии пути, в пикселях. */
    private static final float PATH_STEP = 16f;
    /** Максимум точек на линии пути. */
    private static final int MAX_PATH_SAMPLES = 64;
    /** Максимальное количество тайлов в одной жиле/кластере. */
    private static final int MAX_CLUSTER_TILES = 64;
    /** Максимальный радиус жилы от стартовой точки (в тайлах). */
    private static final int MAX_CLUSTER_RADIUS = 10;
    /**
     * Насколько дальше края зоны огня ставится точка отхода, в пикселях (6 тайлов).
     * Не меньше радиуса "долетел" у паники (MinersFDAI.RETREAT_ARRIVE_DIST): иначе юнит считается
     * долетевшим, ещё находясь в зоне, и паника повторяет ему команду отхода.
     */
    private static final float ESCAPE_MARGIN = 48f;

    /** Кэш isCoreOreSafe на один цикл: ядро -> ресурс -> безопасно. Сбрасывается в refreshThreat. */
    private static final ObjectMap<Building, ObjectMap<Item, Boolean>> coreOreSafeCache = new ObjectMap<>();

    static final Seq<Cluster> clusters = new Seq<>();
    /** Вражеские пушки тройками [x, y, радиус+запас], обновляется раз в цикл ИИ. */
    private static final FloatSeq dangerTilesData = new FloatSeq();

    private OreSafety() {}


    // ================== СКАНИРОВАНИЕ ЖИЛ ==================

    /** Строит жилы по всей карте. Вызывать один раз на WorldLoadEvent. */
    public static void scan() {
        clusters.clear();

        if (Vars.world == null || Vars.world.width() == 0 || Vars.world.height() == 0) return;

        int w = Vars.world.width(), h = Vars.world.height();

        // Один проход по карте для снятия карты дропов.
        Item[] dropGrid = new Item[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                Tile t = Vars.world.tile(x, y);
                if (t == null) continue;
                dropGrid[x + y * w] = t.drop();
            }
        }

        boolean[] visited = new boolean[w * h];
        // Используем IntSeq как BFS-очередь (быстро и без аллокаций памяти)
        IntSeq queue = new IntSeq();

        for (int start = 0; start < w * h; start++) {
            if (visited[start] || dropGrid[start] == null) continue;

            Item item = dropGrid[start];
            queue.clear();
            queue.add(start);
            visited[start] = true;

            int startX = start % w, startY = start / w;
            long sumX = 0, sumY = 0;
            int head = 0;

            // BFS-обход с ограничением по размеру и радиусу
            while (head < queue.size && queue.size < MAX_CLUSTER_TILES) {
                int cur = queue.get(head++);
                int cx = cur % w, cy = cur / w;
                sumX += cx;
                sumY += cy;

                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        if (dx == 0 && dy == 0) continue;
                        int nx = cx + dx, ny = cy + dy;
                        if (nx < 0 || ny < 0 || nx >= w || ny >= h) continue;

                        // Ограничение: не уходим дальше MAX_CLUSTER_RADIUS от начала жилы
                        if (Math.abs(nx - startX) > MAX_CLUSTER_RADIUS || Math.abs(ny - startY) > MAX_CLUSTER_RADIUS) continue;

                        int nidx = nx + ny * w;
                        if (visited[nidx] || dropGrid[nidx] != item) continue;

                        visited[nidx] = true;
                        queue.add(nidx);

                        // Если достигли лимита тайлов на жилу — прекращаем расширение
                        if (queue.size >= MAX_CLUSTER_TILES) break;
                    }
                    if (queue.size >= MAX_CLUSTER_TILES) break;
                }
            }

            // Досчитываем координаты для оставшихся в очереди тайлов (если вышли по брейку)
            while (head < queue.size) {
                int cur = queue.get(head++);
                sumX += (cur % w);
                sumY += (cur / w);
            }

            int count = queue.size;
            if (count == 0) continue;

            Cluster c = new Cluster();
            c.item = item;
            c.tiles = count;
            c.x = (sumX / (float) count) * 8f + 4f;
            c.y = (sumY / (float) count) * 8f + 4f;

            // Образцы раскидываем равномерно внутри этого локального кластера
            int sampleCount = Math.min(MAX_SAMPLES, count);
            int stride = Math.max(1, count / sampleCount);
            c.sampleX = new int[sampleCount];
            c.sampleY = new int[sampleCount];
            for (int i = 0; i < sampleCount; i++) {
                int idx = queue.get(i * stride);
                c.sampleX[i] = idx % w;
                c.sampleY[i] = idx / w;
            }

            clusters.add(c);
        }

        Log.info("OreSafety: found @ veins after clustering.", clusters.size);
    }

    // ================== УГРОЗА ==================

    /** Обновляет список вражеских пушек/зон и пересчитывает угрозу/свободность жил. Раз в цикл ИИ. */
    public static void refreshThreat(boolean enabled) {
        dangerTilesData.clear();
        coreOreSafeCache.clear();
        if (enabled) {
            // --- 1. СБОР ПУШЕК ---
            if (player != null) {
                for (Building b : Groups.build) {
                    if (b == null || b.team == player.team()) continue;
                    if (!(b.block instanceof Turret turret)) continue;
                    if (!turret.targetAir) continue;
                    dangerTilesData.add(b.x, b.y, turret.range + turretSafeRadius * 8f);
                }
            }

            // --- 2. ЗОНЫ ВЫСАДКИ ---
            float baseDropZone = Vars.state.rules.dropZoneRadius;
            float extraMargin = spawnSafeRadius * 8f;
            float totalDangerRadius = baseDropZone + extraMargin;

            for (Tile spawnTile : Vars.spawner.getSpawns()) {
                float px = spawnTile.worldx();
                float py = spawnTile.worldy();

                dangerTilesData.add(px, py, totalDangerRadius);
            }
        }

        // --- 3. ПЕРЕСЧЕТ ЖИЛ ---
        for (Cluster c : clusters) {
            c.threatened = false;
            int free = 0;
            for (int i = 0; i < c.sampleX.length; i++) {
                Tile t = Vars.world.tile(c.sampleX[i], c.sampleY[i]);
                if (t == null) continue;
                if (!t.solid()) free++;
                if (isThreatened(t.worldx(), t.worldy())) c.threatened = true;
            }
            c.freeTiles = free > 0;
        }
    }

    /** Находится ли тайл под огнём вражеских пушек. */
    public static boolean isThreatened(float x, float y) {
        return threatIndex(x, y) >= 0;
    }

    /** Индекс в dangerTilesData первой зоны огня, накрывающей точку, или -1. */
    private static int threatIndex(float x, float y) {
        float[] d = dangerTilesData.items;
        for (int i = 0; i < dangerTilesData.size; i += 3) {
            float dx = x - d[i], dy = y - d[i + 1];
            float r = d[i + 2];
            if (dx * dx + dy * dy <= r * r){
                return i;
            }
        }
        return -1;
    }

    /** Доля прямого пути (from -> to), проходящая через зону огня, от 0 до 1. */
    public static float dangerFraction(float fromX, float fromY, float toX, float toY) {
        float dist = Mathf.dst(fromX, fromY, toX, toY);
        int steps = Math.min(MAX_PATH_SAMPLES, Math.max(2, (int) (dist / PATH_STEP)));
        int blocked = 0;
        for (int i = 0; i <= steps; i++) {
            float t = i / (float) steps;
            if (isThreatened(fromX + (toX - fromX) * t, fromY + (toY - fromY) * t)) blocked++;
        }
        return blocked / (float) (steps + 1);
    }

    /** Длина участка прямого пути под огнём, в пикселях. */
    public static float exposure(float fromX, float fromY, float toX, float toY) {
        return dangerFraction(fromX, fromY, toX, toY) * Mathf.dst(fromX, fromY, toX, toY);
    }

    /**
     * Ближайшая точка вне зоны огня: от центра накрывающей зоны наружу, на ESCAPE_MARGIN за её край.
     * Если зоны перекрываются - повторяем для следующей. null, если выбраться так не получилось.
     */
    public static @Nullable Vec2 escapePoint(float x, float y) {
        float px = x, py = y;
        float[] d = dangerTilesData.items;
        for (int iter = 0; iter < 4; iter++) {
            int i = threatIndex(px, py);
            if (i < 0) return new Vec2(px, py);

            float dx = px - d[i], dy = py - d[i + 1];
            float len = Mathf.len(dx, dy);
            if (len < 0.001f) {
                dx = 1f;
                dy = 0f;
                len = 1f;
            }
            float out = d[i + 2] + ESCAPE_MARGIN;
            px = Mathf.clamp(d[i] + dx / len * out, 0f, Vars.world.unitWidth());
            py = Mathf.clamp(d[i + 1] + dy / len * out, 0f, Vars.world.unitHeight());
        }
        return isThreatened(px, py) ? null : new Vec2(px, py);
    }

    // ================== ЗАПРОСЫ ==================

    /**
     * Глобальная проверка: есть ли ХОТЯ БЫ ОДНО ядро, юниты которого могут копать этот ресурс.
     * Без защиты - у ядра есть руда, которую найдёт ванильный MinerAI (тайл без постройки:
     * руда под конвейерами и прочим не копается). С защитой - эта руда ещё и безопасна.
     */
    public static boolean itemAvailable(Item item, boolean safetyEnabled) {
        if (player == null || player.team() == null) return false;

        for (Building core : player.team().cores()) {
            if (safetyEnabled ? isCoreOreSafe(core, item) : Vars.indexer.findClosestOre(core.x, core.y, item) != null) {
                return true;
            }
        }
        return false;
    }

    /**
     * Локальная проверка для конкретного юнита:
     * Безопасна ли эта руда для этого юнита с учетом его позиции и ближайшего ядра?
     */
    public static boolean isItemSafeForUnit(Unit u, Item item) {
        if (u == null) return false;
        Building nearestCore = u.closestCore();
        if (nearestCore == null) return false;

        return isCoreOreSafe(nearestCore, item);
    }

    /**
     * Безопасна ли руда для юнитов этого ядра. Ванильный MinerAI летает между ядром и
     * ближайшим к ядру тайлом руды (indexer.findClosestOre от ядра) по прямой - поэтому
     * проверяем именно этот тайл и весь путь до него: на пути не должно быть ни одной точки под огнём
     * (запас turretSafeRadius уже заложен в радиус зон). Результат кэшируется до следующего refreshThreat.
     */
    public static boolean isCoreOreSafe(Building core, Item item) {
        ObjectMap<Item, Boolean> byItem = coreOreSafeCache.get(core);
        if (byItem == null) {
            byItem = new ObjectMap<>();
            coreOreSafeCache.put(core, byItem);
        }
        Boolean cached = byItem.get(item);
        if (cached != null) return cached;

        Tile ore = Vars.indexer.findClosestOre(core.x, core.y, item);
        boolean safe = ore != null
                && !isThreatened(ore.worldx(), ore.worldy())
                && dangerFraction(core.x, core.y, ore.worldx(), ore.worldy()) <= 0f;
        byItem.put(item, safe);
        return safe;
    }

    /**
     * Ближайшая к точке (x, y) НЕ простреливаемая жила ресурса со свободными тайлами.
     * Используется другими ИИ (например, PolyMinerAI) для выбора безопасной цели копки
     * и для сравнения нескольких ядер между собой по дистанции до нужной руды.
     */
    public static @Nullable Cluster nearestSafeCluster(Item item, float x, float y) {
        Cluster nearest = null;
        float minDst = Float.MAX_VALUE;

        for (Cluster c : clusters) {
            if (c.item != item || !c.freeTiles || c.threatened) continue;
            float dst = (c.x - x) * (c.x - x) + (c.y - y) * (c.y - y);
            if (dst < minDst) {
                minDst = dst;
                nearest = c;
            }
        }

        return nearest;
    }

    /** Есть ли вообще хоть одна безопасная жила этого ресурса на карте. */
    public static boolean hasSafeCluster(Item item) {
        for (Cluster c : clusters) {
            if (c.item == item && c.freeTiles && !c.threatened) return true;
        }
        return false;
    }
}
