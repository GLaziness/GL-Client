package mindustry.client.input;

import arc.*;
import arc.input.*;
import arc.input.KeyBind.*;
import arc.math.*;
import arc.struct.*;
import arc.util.*;

import java.io.*;
import java.util.concurrent.*;

/**
 * GL: reads how deep keys are pressed on magnetic (Hall effect) keyboards, so a light press moves the unit slower.
 * Covers keyboards on the NuPhy firmware (vendor 19F5: NuPhy, Luminkey Magger), which stream the depth of every key over a
 * separate HID interface by themselves. Only listens, nothing is ever written to the keyboard. Windows only.
 */
public class AnalogKeyboard{
    private static final String vendor = "VID_19F5", usage = "UP:0001_U:0000", hidGuid = "{4d1e55b2-f16f-11cf-88cb-001111000030}";
    /** Below this depth the key counts as not pressed: the sensors are never perfectly still. */
    private static final float deadzone = 0.05f;
    /** Digital state is trusted over a zero depth only when the key has been silent for this long (another keyboard is in use). */
    private static final long silentMs = 150;
    /** A device search starts a process, so it runs at launch and then at most this often, when the window gains focus. */
    private static final long searchIntervalMs = 30_000;

    private static final int codes = 256;
    /** Depth from 0 to 1 and the time of the last report, by HID usage of the key. Written only by the reader thread. */
    private static final float[] depths = new float[codes];
    private static final long[] times = new long[codes];
    private static final ObjectIntMap<KeyCode> usages = new ObjectIntMap<>();
    private static final Semaphore searches = new Semaphore(1);

    private static volatile boolean connected;
    private static boolean focused = true;
    private static long lastSearch;
    /** Highest raw value seen, the scale for firmware that doesn't report the full travel. */
    private static int highestValue = 800;

    static{
        KeyCode[] letters = {KeyCode.a, KeyCode.b, KeyCode.c, KeyCode.d, KeyCode.e, KeyCode.f, KeyCode.g, KeyCode.h, KeyCode.i,
            KeyCode.j, KeyCode.k, KeyCode.l, KeyCode.m, KeyCode.n, KeyCode.o, KeyCode.p, KeyCode.q, KeyCode.r, KeyCode.s,
            KeyCode.t, KeyCode.u, KeyCode.v, KeyCode.w, KeyCode.x, KeyCode.y, KeyCode.z, KeyCode.num1, KeyCode.num2,
            KeyCode.num3, KeyCode.num4, KeyCode.num5, KeyCode.num6, KeyCode.num7, KeyCode.num8, KeyCode.num9, KeyCode.num0};
        for(int i = 0; i < letters.length; i++) usages.put(letters[i], 0x04 + i);
        usages.put(KeyCode.right, 0x4F);
        usages.put(KeyCode.left, 0x50);
        usages.put(KeyCode.down, 0x51);
        usages.put(KeyCode.up, 0x52);
    }

    public static void init(){
        if(!OS.isWindows) return;

        lastSearch = Time.millis();
        Threads.daemon("Analog Keyboard", AnalogKeyboard::run);
        Core.app.addListener(new ApplicationListener(){
            @Override
            public void pause(){
                focused = false;
            }

            @Override
            public void resume(){
                focused = true;
                if(!connected && Time.timeSinceMillis(lastSearch) > searchIntervalMs){
                    lastSearch = Time.millis();
                    if(searches.availablePermits() == 0) searches.release();
                }
            }
        });
    }

    /** @return whether a supported keyboard is being read right now. */
    public static boolean connected(){
        return connected;
    }

    /** @return the deepest pressed key of the movement axes, from 0 to 1. */
    public static float depth(KeyBind... binds){
        float depth = 0f;
        for(KeyBind bind : binds){
            if(bind.value.key != null) continue;
            depth = Math.max(depth, Math.max(depths[usages.get(bind.value.min, 0)], depths[usages.get(bind.value.max, 0)]));
        }
        return depth;
    }

    /** Same as {@link Input#axis(KeyBind)}, but between -1 and 1 depending on how deep the keys are pressed. */
    public static float axis(KeyBind bind){
        float digital = Core.input.axis(bind);
        // the keyboard is read past the window, so typing and other programs must be left out here
        if(!connected || !focused || !Core.settings.getBool("analogmovement", true) || Core.scene.hasField()) return digital;

        Axis keys = bind.value;
        if(keys.key != null || keys.min == keys.max || keys.modifiers.length > 0) return digital;

        int min = usages.get(keys.min, -1), max = usages.get(keys.max, -1);
        if(min == -1 || max == -1) return digital;

        long now = Time.millis();
        boolean silent = now - times[min] > silentMs && now - times[max] > silentMs;
        return combine(digital, depths[min], depths[max], silent, Core.settings.getInt("analogfulldepth", 80) / 100f);
    }

    /**
     * @param digital plain state of the axis: -1, 0 or 1
     * @param silent whether the keyboard has reported neither key lately
     * @param full depth that already gives full speed
     */
    static float combine(float digital, float min, float max, boolean silent, float full){
        if(min == 0f && max == 0f && silent) return digital;

        float minSpeed = scale(min, full), maxSpeed = scale(max, full);
        // with both keys held the keyboard itself may pick one of them (SOCD), follow its choice
        if(digital < 0f) return -minSpeed;
        if(digital > 0f) return maxSpeed;
        return maxSpeed - minSpeed;
    }

    static float scale(float depth, float full){
        return Mathf.clamp((depth - deadzone) / Math.max(full - deadzone, 0.01f));
    }

    private static void run(){
        while(true){
            try{
                boolean found = false;
                for(String path : findDevices()) found |= read(path);
                // unplugged: try again soon, otherwise wait for the next focus
                if(found) Thread.sleep(3000);
                else searches.acquire();
            }catch(InterruptedException e){
                return;
            }catch(Throwable e){
                Log.err("Analog keyboard reader failed", e);
                return;
            }
        }
    }

    /** Device paths of the interfaces that stream key depth. May include keyboards that are not plugged in anymore. */
    private static Seq<String> findDevices() throws IOException{
        Seq<String> out = new Seq<>();
        Process process = new ProcessBuilder("reg", "query", "HKLM\\SYSTEM\\CurrentControlSet\\Enum\\HID", "/s", "/v", "HardwareID").redirectErrorStream(true).start();
        try(BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))){
            String key = null, line;
            while((line = reader.readLine()) != null){
                if(line.startsWith("HKEY_")) key = line.trim();
                else if(key != null && line.contains(vendor) && line.contains(usage)) out.add(devicePath(key));
            }
        }
        return out;
    }

    /** Registry key of a HID device to the path it can be opened with. */
    static String devicePath(String key){
        return "\\\\.\\" + key.substring(key.indexOf("\\HID\\") + 1).replace('\\', '#') + "#" + hidGuid;
    }

    /** Reads reports until the keyboard is unplugged. @return whether the device could be opened. */
    private static boolean read(String path){
        try(FileInputStream in = new FileInputStream(path)){
            connected = true;
            Log.info("Analog keyboard connected");
            byte[] report = new byte[1024];
            int length;
            while((length = in.read(report)) > 0) handle(report, length);
        }catch(IOException e){
            if(!connected) return false;
        }finally{
            connected = false;
            java.util.Arrays.fill(depths, 0f);
        }
        Log.info("Analog keyboard disconnected");
        return true;
    }

    /** Report: id 0, A0, unknown, key, value, travel, 6 unknown bytes, full travel; the numbers are 2 bytes, big endian. */
    static void handle(byte[] report, int length){
        if(length < 17 || (report[1] & 0xff) != 0xA0) return;
        int key = u16(report, 3), value = u16(report, 5), travel = u16(report, 7), full = u16(report, 15);
        if(key >= codes) return; // modifiers

        highestValue = Math.max(highestValue, value);
        // travel is in 0.01 mm; older firmware has something else in place of the full travel
        boolean measured = full >= 100 && full <= 600 && travel <= full + 50;
        depths[key] = Mathf.clamp(measured ? travel / (float)full : value / (float)highestValue);
        times[key] = Time.millis();
    }

    private static int u16(byte[] data, int offset){
        return (data[offset] & 0xff) << 8 | (data[offset + 1] & 0xff);
    }
}
