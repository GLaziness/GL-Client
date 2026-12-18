package mindustry.client.fallen;

import arc.*;
import arc.scene.*;
import mindustry.game.EventType.*;

import static arc.Core.scene;

/**
 * Колесо мыши крутит панель, пока курсор над ней, иначе — зумит камеру
 * (DesktopInput не зумит, пока у сцены есть фокус прокрутки).
 */
public class HoverScroll{
    private static boolean initialized;

    /** Вызывать каждый кадр из update() панели прокрутки. */
    public static void update(Element pane){
        init();
        Element hit = scene.hit(Core.input.mouseX(), Core.input.mouseY(), true);
        if(hit != null && hit.isDescendantOf(pane)){
            scene.setScrollFocus(pane);
        }else if(scene.getScrollFocus() == pane){
            scene.setScrollFocus(null);
        }
    }

    /**
     * Скрытые элементы не обновляются и сами фокус не отпустят (закрыли окно или спрятали HUD, пока курсор был над ним),
     * поэтому раз в кадр снимаем фокус с невидимых элементов.
     */
    private static void init(){
        if(initialized) return;
        initialized = true;
        Events.run(Trigger.update, () -> {
            Element focus = scene.getScrollFocus();
            if(focus != null && !shown(focus)) scene.setScrollFocus(null);
        });
    }

    private static boolean shown(Element e){
        if(e.getScene() == null) return false;
        for(; e != null; e = e.parent){
            if(!e.visible) return false;
        }
        return true;
    }
}
