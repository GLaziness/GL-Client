package mindustry.client.fallen;

import arc.*;
import arc.math.*;
import arc.struct.*;
import arc.util.*;
import mindustry.game.EventType.*;
import mindustry.gen.*;
import mindustry.world.blocks.distribution.*;
import mindustry.world.blocks.storage.*;

/**
 * Пропускная способность логистики для показа эффективности в панели: сколько предметов в секунду
 * реально проходит через конвейер, мост или разгрузчик. Блоки сами зовут {@link #count} на каждый предмет,
 * трекер раз в секунду переводит счётчики в предметы/с со сглаживанием.
 */
public class ThroughputTracker{
    /** Включается панелью, только пока показ логистики нужен - иначе счётчики не трогаются вообще. */
    public static boolean enabled = false;

    private static final float sampleInterval = 60f, minRate = 0.01f;
    /** Затор: блок забит предметами, а пропускает меньше этой доли от максимума. */
    private static final float jamFraction = 0.25f;

    private static final IntIntMap counts = new IntIntMap();
    private static final IntFloatMap rates = new IntFloatMap();
    private static final IntSeq keys = new IntSeq();
    private static float timer;

    public static void init(){
        Events.run(Trigger.update, ThroughputTracker::update);
        Events.on(WorldLoadEvent.class, e -> clear());
    }

    /** Через блок прошёл один предмет. */
    public static void count(Building build){
        if(enabled) counts.increment(build.pos());
    }

    /** Через блок прошло сразу несколько предметов (пачка пластанового конвейера). */
    public static void count(Building build, int amount){
        if(enabled) counts.put(build.pos(), counts.get(build.pos(), 0) + amount);
    }

    /** Время замера в секундах (настройка eff-window): за сколько примерно усредняется значение. */
    public static float window(){
        return Math.max(1, Core.settings.getInt("eff-window", 10));
    }

    /** Блок забит предметами, но почти ничего не пропускает: дальше его не пускают. */
    public static boolean jammed(Building build){
        boolean full;
        if(build instanceof Conveyor.ConveyorBuild c) full = c.len >= build.block.itemCapacity;
        else if(build instanceof StackConveyor.StackConveyorBuild || build instanceof ItemBridge.ItemBridgeBuild){
            full = build.items != null && build.items.total() >= build.block.itemCapacity;
        }else return false;

        return full && rate(build) < maxRate(build) * jamFraction;
    }

    /** Предметов в секунду через блок; 0 - ничего не проходит или ещё не измерено. */
    public static float rate(Building build){
        return rates.get(build.pos(), 0f);
    }

    /** Максимум предметов в секунду для блока с учётом ускорителя; 0 - блок не отслеживается. */
    public static float maxRate(Building build){
        float max = 0f;
        if(build.block instanceof Conveyor c) max = c.displayedSpeed;
        else if(build.block instanceof StackConveyor s) max = s.itemCapacity * s.speed * 60f;
        else if(build.block instanceof BufferedItemBridge b) max = b.displayedSpeed;
        else if(build.block instanceof ItemBridge b && b.transportTime > 0f) max = 60f / b.transportTime;
        else if(build.block instanceof Unloader u && u.speed > 0f) max = 60f / u.speed;
        return max * build.timeScale();
    }

    private static void update(){
        if(!enabled){
            if(rates.size > 0 || counts.size > 0) clear();
            return;
        }

        timer += Time.delta;
        if(timer < sampleInterval) return;
        float seconds = timer / 60f;
        timer = 0f;

        // все, что уже имеют значение, плюс новые - у кого за секунду ничего не прошло, плавно уходят в 0
        keys.clear();
        for(var e : rates) keys.add(e.key);
        for(var e : counts) if(!rates.containsKey(e.key)) keys.add(e.key);

        // экспоненциальное сглаживание с постоянной времени = окну замера
        float alpha = 1f - (float)Math.exp(-seconds / window());

        for(int i = 0; i < keys.size; i++){
            int pos = keys.get(i);
            float now = counts.get(pos, 0) / seconds;
            float value = Mathf.lerp(rates.get(pos, now), now, alpha);
            if(value < minRate && now == 0f) rates.remove(pos, 0f);
            else rates.put(pos, value);
        }
        counts.clear();
    }

    private static void clear(){
        counts.clear();
        rates.clear();
        timer = 0f;
    }
}
