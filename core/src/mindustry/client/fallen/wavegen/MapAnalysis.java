package mindustry.client.fallen.wavegen;

import arc.struct.*;
import mindustry.content.*;
import mindustry.game.*;
import mindustry.type.*;
import mindustry.world.*;

import static mindustry.Vars.*;

/** То, что генератору нужно знать о карте. Можно собрать из открытой карты или заполнить вручную (тесты). */
public class MapAnalysis{
    /** Упакованные позиции точек спавна (Point2.pack / Tile.pos). */
    public IntSeq spawns = new IntSeq();
    public int width, height;
    /** Не твёрдые тайлы без глубокой воды. */
    public int openTiles;
    /** Точки спавна на воде (любой жидкий пол под точкой или вокруг неё) — только с них может выходить флот. */
    public IntSeq waterSpawns = new IntSeq();
    /** Есть хотя бы одна водная точка спавна. */
    public boolean water;
    /** Интервалы карты, секунды. */
    public float waveSpacing = 120, initialWaveSpacing = 0;
    public boolean waitEnemies, waveTimer = true, airUseSpawns;
    public int unitCap;
    public Team waveTeam = Team.crux;

    /** Сколько точек спавнят группу: spawn == -1 — каждая точка, иначе только указанная (если есть на карте). */
    public int points(SpawnGroup group){
        if(group.spawn == -1) return spawns.size;
        return spawns.contains(group.spawn) ? 1 : 0;
    }

    /** Может ли юнит выйти с точки: флот — только с водной. */
    public boolean canSpawn(UnitType type, int pos){
        return !type.naval || waterSpawns.contains(pos);
    }

    /** Время первой волны, секунды. */
    public float firstWave(){
        return initialWaveSpacing <= 0 ? waveSpacing * 2f : initialWaveSpacing;
    }

    /** 0 маленькая, 1 средняя, 2 большая. */
    public int autoClass(){
        if(openTiles < 20000) return 0;
        if(openTiles < 70000) return 1;
        return 2;
    }

    public static MapAnalysis fromWorld(){
        MapAnalysis m = new MapAnalysis();
        m.width = world.width();
        m.height = world.height();

        for(Tile tile : world.tiles){
            if(tile.overlay() == Blocks.spawn) m.spawns.add(tile.pos());
            if(!tile.solid() && !tile.floor().isDeep()) m.openTiles++;
        }

        //флот плавает по любому жидкому полу (как EntityCollisions.waterSolid), наземный спавн разбрасывает
        //юнитов в радиусе ~2 тайлов: точка водная, если жидкий пол под ней или на большей части этого круга
        for(int i = 0; i < m.spawns.size; i++){
            Tile s = world.tile(m.spawns.get(i));
            int liquid = 0, total = 0;
            for(int dx = -2; dx <= 2; dx++){
                for(int dy = -2; dy <= 2; dy++){
                    if(dx * dx + dy * dy > 4) continue;
                    Tile t = world.tile(s.x + dx, s.y + dy);
                    total++;
                    if(t != null && !t.solid() && t.floor().isLiquid) liquid++;
                }
            }
            if((!s.solid() && s.floor().isLiquid) || liquid * 2 > total) m.waterSpawns.add(s.pos());
        }
        m.water = !m.waterSpawns.isEmpty();

        m.waveSpacing = state.rules.waveSpacing / 60f;
        m.initialWaveSpacing = state.rules.initialWaveSpacing / 60f;
        m.waitEnemies = state.rules.waitEnemies;
        m.waveTimer = state.rules.waveTimer;
        m.airUseSpawns = state.rules.airUseSpawns;
        m.unitCap = state.rules.unitCap;
        m.waveTeam = state.rules.waveTeam;
        return m;
    }
}
