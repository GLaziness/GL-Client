package mindustry.client.fallen;

import arc.Core;
import arc.scene.ui.ScrollPane;
import arc.scene.ui.TextField;
import arc.scene.ui.layout.Table;
import arc.struct.ObjectSet;
import arc.struct.Seq;
import arc.util.Time;
import arc.util.Tmp;
import mindustry.content.Blocks;
import mindustry.entities.units.BuildPlan;
import mindustry.game.Team;
import mindustry.gen.Building;
import mindustry.gen.Call;
import mindustry.gen.Icon;
import mindustry.gen.Unit;
import mindustry.ui.Styles;
import mindustry.ui.dialogs.BaseDialog;
import mindustry.world.Block;
import mindustry.world.Build;
import mindustry.world.Tile;
import mindustry.world.blocks.ConstructBlock;
import mindustry.world.blocks.defense.turrets.Turret;
import mindustry.world.blocks.storage.CoreBlock;

import java.util.Objects;

import static mindustry.Vars.content;
import static mindustry.Vars.control;
import static mindustry.Vars.player;
import static mindustry.Vars.state;
import static mindustry.Vars.world;

public class CustomBuildLogic {

    private static final Seq<FDConfigRequest> configQueue = new Seq<>();
    private static float configTimer = 0f;
    private static final float CONFIG_DELAY = 10f;

    private static final Seq<FDRotateRequest> rotateQueue = new Seq<>();
    private static float rotateTimer = 0f;
    private static final float ROTATE_DELAY = 10f;

    private static final Seq<PendingBuild> pendingBuilds = new Seq<>();
    private static float pendingTimer = 0f;
    private static final float PENDING_DELAY = 6f;

    public static void update() {
        if (!state.isGame()) {
            configQueue.clear();
            rotateQueue.clear();
            pendingBuilds.clear();
            return;
        }
        if (state.isPaused()) return;

        updateConfigQueue();
        updateRotateQueue();
        updatePendingBuilds();
    }

    private static void updateConfigQueue() {
        if (configQueue.isEmpty()) return;

        configTimer += Time.delta;
        if (configTimer < CONFIG_DELAY) return;
        configTimer = 0f;

        // Берем первый запрос, но НЕ удаляем его пока не обработаем
        FDConfigRequest req = configQueue.first();
        Building building = req.resolve();

        // Если здание не найдено (например, еще строится, снесено или заменено другим блоком)
        if (building == null) {
            req.attempts++;
            if (req.attempts > 100) {
                configQueue.remove(0);
            }
            return;
        }

        configQueue.remove(0);

        Object currentConfig = (building instanceof ConstructBlock.ConstructBuild co) ? co.lastConfig : building.config();

        if (!Objects.equals(currentConfig, req.config)) {
            Call.tileConfig(player, building, req.config);
        }
    }

    private static void updateRotateQueue() {
        if (rotateQueue.isEmpty()) return;

        rotateTimer += Time.delta;
        if (rotateTimer < ROTATE_DELAY) return;
        rotateTimer = 0f;

        FDRotateRequest req = rotateQueue.first();
        Building building = req.resolve();

        if (building == null) {
            req.attempts++;
            if (req.attempts > 100) {
                rotateQueue.remove(0);
            }
            return;
        }

        // Блок ещё в процессе стройки — поворот не имеет смысла, ждём завершения
        if (building instanceof ConstructBlock.ConstructBuild) {
            req.attempts++;
            if (req.attempts > 100) {
                rotateQueue.remove(0);
            }
            return;
        }

        if (building.rotation == req.target) {
            rotateQueue.remove(0);
            return;
        }

        req.attempts++;
        if (req.attempts > 20) {
            // не удаётся довернуть за разумное время — сдаёмся, чтобы не спамить
            rotateQueue.remove(0);
            return;
        }

        int diff = ((req.target - building.rotation) % 4 + 4) % 4;
        boolean clockwise = diff <= 2; // при diff == 2 направление не важно, выбираем по часовой
        Call.rotateBlock(player, building, clockwise);
    }

    private static final String PROTECTED_BLOCKS_KEY = "placeSchematicProtectedBlocks";
    private static final ObjectSet<Block> protectedBlocks = new ObjectSet<>();
    private static boolean protectedLoaded = false;

    private static void ensureProtectedLoaded() {
        if (protectedLoaded) return;
        protectedLoaded = true;
        protectedBlocks.clear();

        if (!Core.settings.has(PROTECTED_BLOCKS_KEY)) {
            resetProtectedToDefaults(false);
            return;
        }

        String raw = Core.settings.getString(PROTECTED_BLOCKS_KEY, "");
        if (!raw.isEmpty()) {
            for (String name : raw.split(",")) {
                if (name.isEmpty()) continue;
                Block b = content.block(name);
                if (b != null) {
                    protectedBlocks.add(b);
                }
            }
        }
    }

    private static void resetProtectedToDefaults(boolean save) {
        protectedBlocks.clear();
        for (Block b : content.blocks()) {
            if (b instanceof CoreBlock) {
                protectedBlocks.add(b);
            }
        }
        protectedBlocks.add(Blocks.itemSource);
        protectedBlocks.add(Blocks.liquidSource);
        protectedBlocks.add(Blocks.powerSource);

        if (save) {
            saveProtectedBlocks();
        }
    }

    private static void saveProtectedBlocks() {
        StringBuilder sb = new StringBuilder();
        for (Block b : protectedBlocks) {
            if (sb.length() > 0) sb.append(',');
            sb.append(b.name);
        }
        Core.settings.put(PROTECTED_BLOCKS_KEY, sb.toString());
    }

    public static void showProtectedBlocksDialog() {
        ensureProtectedLoaded();

        BaseDialog dialog = new BaseDialog(arc.Core.bundle.get("gl.fd.protected.title"));
        dialog.cont.defaults().pad(4f);

        TextField searchField = new TextField();
        searchField.setMessageText(arc.Core.bundle.get("gl.fd.protected.search"));

        Table grid = new Table();
        final Runnable[] rebuildGrid = {null};

        rebuildGrid[0] = () -> {
            grid.clearChildren();
            String query = searchField.getText().trim().toLowerCase();
            int cols = 10;
            int col = 0;

            for (Block b : content.blocks()) {
                if (!b.hasBuilding() || b instanceof ConstructBlock || b == Blocks.spawn) continue;
                if (!query.isEmpty()
                        && !b.localizedName.toLowerCase().contains(query)
                        && !b.name.toLowerCase().contains(query)) {
                    continue;
                }

                grid.button(t -> t.image(b.uiIcon).size(32f), Styles.clearTogglei, () -> {
                    if (!protectedBlocks.add(b)) {
                        protectedBlocks.remove(b);
                    }
                    saveProtectedBlocks();
                }).checked(btn -> protectedBlocks.contains(b))
                        .size(44f).pad(2f).tooltip(b.localizedName);

                if (++col % cols == 0) {
                    grid.row();
                }
            }
        };

        searchField.changed(rebuildGrid[0]);
        rebuildGrid[0].run();

        dialog.cont.table(top -> {
            top.image(Icon.zoom).padRight(6f);
            top.add(searchField).width(280f).padRight(8f);
            top.button("@settings.reset", () -> {
                resetProtectedToDefaults(true);
                rebuildGrid[0].run();
            }).height(38f).padRight(4f);
            top.button(arc.Core.bundle.get("gl.fd.protected.clear"), () -> {
                protectedBlocks.clear();
                saveProtectedBlocks();
                rebuildGrid[0].run();
            }).height(38f);
        }).row();

        dialog.cont.label(() -> arc.Core.bundle.format("gl.fd.protected.count", protectedBlocks.size)).padBottom(4f).row();

        ScrollPane pane = new ScrollPane(grid);
        pane.setFadeScrollBars(false);
        dialog.cont.add(pane).size(520f, 380f).row();

        dialog.addCloseButton();
        dialog.show();
    }

    private static boolean isProtected(Building b) {
        if (b == null) return false;
        if (b.block == Blocks.spawn) return true;
        ensureProtectedLoaded();
        return protectedBlocks.contains(b.block);
    }

    /**
     * Турели наводятся автоматически, вручную довернуть их через Call.rotateBlock нельзя,
     * поэтому для них разница в повороте не должна считаться причиной сноса/доворота.
     */
    private static boolean isRotationIgnorable(Block block) {
        return block instanceof Turret;
    }

    private static boolean isUnplaceable(Block block) {
        if (block instanceof CoreBlock) return true;
        if (block == Blocks.spawn || block == Blocks.powerVoid) return true;
        return false;
    }

    private static class FDConfigRequest {
        final int x, y;
        final Object config;
        final Team team;
        final Block expectedBlock;
        int attempts = 0;

        FDConfigRequest(Building b, Object c) {
            this.x = b.tileX();
            this.y = b.tileY();
            this.config = c;
            this.team = b.team;
            this.expectedBlock = b.block;
        }

        Building resolve() {
            Building b = world.build(x, y);
            // Проверяем не только команду, но и что это всё ещё тот же блок:
            // иначе конфиг может улететь на здание, построенное на месте снесённого.
            if (b != null && b.team == team && b.block == expectedBlock) return b;
            return null;
        }
    }

    private static class FDRotateRequest {
        final int x, y, target;
        final Team team;
        final Block expectedBlock;
        int attempts = 0;

        FDRotateRequest(Building b, int target) {
            this.x = b.tileX();
            this.y = b.tileY();
            this.target = target;
            this.team = b.team;
            this.expectedBlock = b.block;
        }

        Building resolve() {
            Building b = world.build(x, y);
            if (b != null && b.team == team && b.block == expectedBlock) return b;
            return null;
        }
    }

    private static void queueConfig(Building building, Object config) {
        if (building == null) return;

        for (var other : configQueue) {
            if (other.x == building.tileX() && other.y == building.tileY()) {
                return;
            }
        }
        configQueue.add(new FDConfigRequest(building, config));
    }

    private static void queueRotation(Building building, int targetRotation) {
        if (building == null) return;

        for (var other : rotateQueue) {
            if (other.x == building.tileX() && other.y == building.tileY()) {
                return;
            }
        }
        rotateQueue.add(new FDRotateRequest(building, targetRotation));
    }

    /** Тот же блок в той же точке, поворот не учитывается. */
    private static boolean isSameBlock(Building b, BuildPlan s) {
        if (b == null || s == null || s.block == null) return false;

        if (b instanceof ConstructBlock.ConstructBuild co) {
            return co.current == s.block && co.tileX() == s.x && co.tileY() == s.y;
        }

        return b.tileX() == s.x && b.tileY() == s.y && b.block == s.block;
    }

    /** Тот же блок, в той же точке, и (если важно) с тем же поворотом. */
    private static boolean isSameStructure(Building b, BuildPlan s) {
        if (!isSameBlock(b, s)) return false;

        if (isRotationIgnorable(s.block)) return true;

        if (b instanceof ConstructBlock.ConstructBuild co) {
            return co.rotation == s.rotation || !s.block.rotate;
        }

        if (!s.block.rotate) return true;

        return b.rotation == s.rotation;
    }

    public static void placeSchematicWithCleanup(Seq<BuildPlan> plans) {
        Unit unit = player.unit();
        if (unit == null || plans.isEmpty()) return;

        Seq<BuildPlan> filteredPlans = new Seq<>(plans.size);

        for (BuildPlan s : plans) {
            if (isUnplaceable(s.block)) {
                continue;
            }
            filteredPlans.add(s);
        }
        if (filteredPlans.isEmpty()) return;

        plans = filteredPlans;

        Seq<PendingBuild> newlyPending = new Seq<>();
        ObjectSet<Building> allToRemove = new ObjectSet<>();

        for (BuildPlan s : plans) {
            s.bounds(Tmp.r1);

            Seq<BuildPlan> ready = new Seq<>();
        var pendingIt = pendingBuilds.iterator();
            while (pendingIt.hasNext()) {
                if (Tmp.r1.overlaps(pendingIt.next().plan.bounds(Tmp.r2))) {
                    pendingIt.remove();
                }
            }

            var it = unit.plans.iterator();
            while (it.hasNext()) {
                BuildPlan p = it.next();
                if (!p.breaking && p.x == s.x && p.y == s.y) {
                    control.input.playerPlanTree.remove(p);
                    it.remove();
                }
            }

            final boolean[] fits = {true};
            final Building[] currentBuild = {null};
            ObjectSet<Building> blockers = new ObjectSet<>();

            s.block.iterateTaken(s.x, s.y, (tx, ty) -> {
                Tile tile = world.tile(tx, ty);
                if (tile == null) {
                    fits[0] = false;
                    return;
                }

                Building other = tile.build;
                if (other == null) return;

                if (other.team != player.team() || isProtected(other)) {
                    fits[0] = false;
                    return;
                }

                if (other instanceof ConstructBlock.ConstructBuild co) {
                    if (co.wasConstructing && co.current == s.block && co.tileX() == s.x && co.tileY() == s.y) {
                        currentBuild[0] = other;
                    } else if (co.wasConstructing) {
                        blockers.add(other);
                    }
                    // Если !co.wasConstructing (идёт разборка), просто ждём её завершения в pendingBuilds.
                    return;
                }

                if (isSameBlock(other, s)) {
                    currentBuild[0] = other;
                } else if (other.tileX() != s.x || other.tileY() != s.y || !s.block.canReplace(other.block)) {
                    blockers.add(other);
                }
            });

            if (!fits[0]) {
                continue;
            }

            if (currentBuild[0] != null) {
                Building existing = currentBuild[0];

                if (!(existing instanceof ConstructBlock.ConstructBuild)) {
                    // Тот же блок уже стоит: донастраиваем конфиг и/или доворачиваем, ничего не сносим.
                    if (!Objects.equals(existing.config(), s.config)) {
                        queueConfig(existing, s.config);
                    }
                    if (s.block.rotate && existing.rotation != s.rotation && !isRotationIgnorable(s.block)) {
                        queueRotation(existing, s.rotation);
                    }
                    continue;
                }
                // Блок ещё строится - оставляем план, чтобы стройка завершилась/доворот произошёл позже.
            }

            allToRemove.addAll(blockers);
            newlyPending.add(new PendingBuild(new BuildPlan(s.x, s.y, s.rotation, s.block, s.config)));
        }

        if (!allToRemove.isEmpty()) {
            Seq<BuildPlan> breakBatch = UnitSchemBuilder.shouldInterceptBreaks() ? new Seq<>() : null;
            for (Building b : allToRemove) {
                if (isProtected(b)) continue;

                BuildPlan breakPlan = new BuildPlan(b.tileX(), b.tileY());
                breakPlan.breaking = true;

                if (!hasBreakPlanAt(unit, breakPlan.x, breakPlan.y)) {
                    if (breakBatch != null && !UnitSchemBuilder.isActiveProcessorAt(breakPlan.x, breakPlan.y)) {
                        breakBatch.add(breakPlan);
                    } else {
                        unit.plans.addLast(breakPlan);
                        control.input.playerPlanTree.insert(breakPlan);
                    }
                }
            }
            if (breakBatch != null && !breakBatch.isEmpty() && !UnitSchemBuilder.enqueueAuto(breakBatch)) {
                for (BuildPlan bp : breakBatch) {
                    unit.plans.addLast(bp);
                    control.input.playerPlanTree.insert(bp);
                }
            }
        }

        if (!newlyPending.isEmpty()) {
            pendingBuilds.addAll(newlyPending);
            processPendingBuilds();
        }
    }

    private static void updatePendingBuilds() {
        if (pendingBuilds.isEmpty()) return;

        pendingTimer += Time.delta;
        if (pendingTimer < PENDING_DELAY) return;
        pendingTimer = 0f;

        processPendingBuilds();
    }

    private static void processPendingBuilds() {
        Unit unit = player.unit();
        if (unit == null) return;

        Seq<BuildPlan> ready = new Seq<>();
        var pendingIt = pendingBuilds.iterator();
        while (pendingIt.hasNext()) {
            PendingBuild pending = pendingIt.next();
            BuildPlan s = pending.plan;

            final boolean[] blocked = {false};
            final boolean[] permanentBlock = {false};
            final boolean[] stillHasWork = {false};
            final Building[] completedSame = {null};
            final boolean[] constructingSame = {false};

            s.block.iterateTaken(s.x, s.y, (tx, ty) -> {
                Tile tile = world.tile(tx, ty);
                if (tile == null) {
                    permanentBlock[0] = true;
                    return;
                }

                Building other = tile.build;
                if (other == null) return;

                if (other.team != player.team() || isProtected(other)) {
                    permanentBlock[0] = true;
                    return;
                }

                if (other instanceof ConstructBlock.ConstructBuild co) {
                    if (co.wasConstructing && co.current == s.block && co.tileX() == s.x && co.tileY() == s.y) {
                        constructingSame[0] = true;
                    } else {
                        blocked[0] = true;
                        // Если идёт разборка (!wasConstructing) или в очереди есть снос этого ConstructBuild — ждём.
                        if (!co.wasConstructing || hasBreakPlanAt(unit, co.tileX(), co.tileY())) {
                            stillHasWork[0] = true;
                        }
                    }
                    return;
                }

                if (isSameBlock(other, s)) {
                    completedSame[0] = other;
                    return;
                }

                if (other.tileX() == s.x && other.tileY() == s.y && s.block.canReplace(other.block)) {
                    return;
                }

                blocked[0] = true;
                if (hasBreakPlanAt(unit, other.tileX(), other.tileY())) {
                    stillHasWork[0] = true;
                }
            });

            if (permanentBlock[0]) {
                pendingIt.remove();
                continue;
            }

            if (completedSame[0] != null) {
                Building existing = completedSame[0];
                if (!Objects.equals(existing.config(), s.config)) {
                    queueConfig(existing, s.config);
                }
                if (s.block.rotate && existing.rotation != s.rotation && !isRotationIgnorable(s.block)) {
                    queueRotation(existing, s.rotation);
                }
                pendingIt.remove();
                continue;
            }

            if (blocked[0]) {
                if (!stillHasWork[0]) {
                    // Снос был отменён игроком или место занял незапланированный блок — не зависаем.
                    pendingIt.remove();
                }
                continue;
            }

            if (!constructingSame[0] && !Build.validPlaceIgnoreUnits(s.block, player.team(), s.x, s.y, s.rotation, true, false)) {
                // Место чисто от построек, но рельеф/правила не дают поставить блок.
                pendingIt.remove();
                continue;
            }

            ready.add(s);
            pendingIt.remove();
        }

        if (!ready.isEmpty()) {
            if (!UnitSchemBuilder.shouldInterceptPlans() || !UnitSchemBuilder.enqueueAuto(ready)) {
                for (BuildPlan s : ready) {
                    unit.addBuild(s);
                }
            }
        }
    }

    private static boolean hasBreakPlanAt(Unit unit, int x, int y) {
        if (UnitSchemBuilder.hasBreakPlanAt(x, y)) return true;
        for (BuildPlan p : unit.plans) {
            if (p.breaking && p.x == x && p.y == y) {
                return true;
            }
        }
        return false;
    }

    private static class PendingBuild {
        final BuildPlan plan;

        PendingBuild(BuildPlan plan) {
            this.plan = plan;
        }
    }

}