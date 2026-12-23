package mindustry.client.input;

import arc.input.*;
import arc.input.KeyBind.*;
import org.junit.jupiter.api.*;

import static org.junit.jupiter.api.Assertions.*;

public class AnalogKeyboardTest{
    static final KeyBind bind = KeyBind.add("analogtest", new Axis(KeyCode.a, KeyCode.d), "test");

    /** A report as sent by a Magger68 Ultra. */
    static void report(int key, int value, int travel, int full){
        int[] words = {key, value, travel, 58881, 65281, 1541, full, 35246};
        byte[] data = new byte[65];
        data[1] = (byte)0xA0;
        data[2] = 0x10;
        for(int i = 0; i < words.length; i++){
            data[3 + i * 2] = (byte)(words[i] >> 8);
            data[4 + i * 2] = (byte)words[i];
        }
        AnalogKeyboard.handle(data, data.length);
    }

    @Test
    void readsDepth(){
        report(0x07, 4625, 256, 341);
        assertEquals(256 / 341f, AnalogKeyboard.depth(bind), 0.001f);
        report(0x07, 0, 0, 341);
        assertEquals(0f, AnalogKeyboard.depth(bind));
        // firmware without the full travel
        report(0x04, 400, 100, 0);
        assertTrue(AnalogKeyboard.depth(bind) > 0f);
        report(0x04, 0, 0, 0);
        // modifiers have codes past the table
        assertDoesNotThrow(() -> report(0xff05, 400, 100, 341));
    }

    @Test
    void lightPressIsSlower(){
        float light = AnalogKeyboard.combine(0f, 0f, 0.3f, false, 0.8f), deep = AnalogKeyboard.combine(1f, 0f, 0.6f, false, 0.8f);
        assertTrue(light > 0f && light < deep && deep < 1f);
        assertEquals(1f, AnalogKeyboard.combine(1f, 0f, 0.8f, false, 0.8f), 0.001f);
        assertEquals(-1f, AnalogKeyboard.combine(-1f, 1f, 0f, false, 0.8f), 0.001f);
        assertEquals(0f, AnalogKeyboard.combine(0f, 0.02f, 0f, false, 0.8f));
    }

    @Test
    void otherKeyboardStaysDigital(){
        assertEquals(1f, AnalogKeyboard.combine(1f, 0f, 0f, true, 0.8f));
        assertEquals(0f, AnalogKeyboard.combine(1f, 0f, 0f, false, 0.8f));
    }

    @Test
    void bothKeysFollowTheKeyboard(){
        assertEquals(1f, AnalogKeyboard.combine(1f, 1f, 1f, false, 0.8f), 0.001f);
        assertEquals(-1f, AnalogKeyboard.combine(-1f, 1f, 1f, false, 0.8f), 0.001f);
        assertEquals(0f, AnalogKeyboard.combine(0f, 1f, 1f, false, 0.8f), 0.001f);
    }

    @Test
    void buildsDevicePath(){
        assertEquals("\\\\.\\HID#VID_19F5&PID_FC66&MI_01#8&37ab989d&0&0000#{4d1e55b2-f16f-11cf-88cb-001111000030}",
            AnalogKeyboard.devicePath("HKEY_LOCAL_MACHINE\\SYSTEM\\CurrentControlSet\\Enum\\HID\\VID_19F5&PID_FC66&MI_01\\8&37ab989d&0&0000"));
    }
}
