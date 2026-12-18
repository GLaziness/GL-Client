package mindustry.client.fallen;

import arc.*;
import arc.util.*;
import mindustry.content.*;
import mindustry.game.EventType.*;
import mindustry.gen.*;

import static mindustry.Vars.*;

/** ПКМ по кнопке "Взять мегу": раз в 30 секунд садиться в свободную мегу команды, если ещё не в ней. */
public class AutoMega{
    public static boolean enabled = Core.settings.getBool("automegamode", false);

    private static final float checkInterval = 30f * 60f;
    private static float timer = checkInterval;

    public static void init(){
        Events.run(Trigger.update, AutoMega::update);
    }

    public static void toggle(){
        enabled = !enabled;
        Core.settings.put("automegamode", enabled);
        timer = checkInterval; // при включении проверить сразу
        ui.showInfoFade(Core.bundle.get("client.fdpanel.mega.auto") + ": " + Core.bundle.get(enabled ? "mod.enabled" : "mod.disabled"));
    }

    private static void update(){
        if(!enabled || !state.isGame()) return;

        timer += Time.delta;
        if(timer < checkInterval) return;
        timer = 0f;

        if(!state.rules.possessionAllowed || (!player.dead() && player.unit().type == UnitTypes.mega)) return;

        Unit mega = ui.unitPicker.findUnit(UnitTypes.mega);
        if(mega != null) Call.unitControl(player, mega);
    }
}
