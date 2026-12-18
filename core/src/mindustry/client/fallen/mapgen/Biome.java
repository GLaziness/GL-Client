package mindustry.client.fallen.mapgen;

import arc.*;
import arc.struct.*;
import arc.util.serialization.*;
import mindustry.content.*;
import mindustry.world.*;

import static mindustry.Vars.*;
import static mindustry.client.fallen.mapgen.GenMap.b;

/** Набор полов/стен для генераторов. Редактируется в BiomeDialog, хранится в terrain-gen/biomes.json. */
public class Biome{
    /** старое место хранения (настройки игры), переносится в biomes.json */
    static final String legacyKey = "fdgen-biomes";
    static final ObjectSet<String> builtin = ObjectSet.with("grass", "desert", "snow", "ash", "erekir", "chaos");
    private static Seq<Biome> all;

    public String name;
    /** повтор блока в списке = больше площади под него */
    public Seq<Block> floors, walls, cityFloors;
    public Block shallow, deep, cityWall;

    public Biome(String name, Seq<Block> floors, Seq<Block> walls, Block shallow, Block deep, Block cityWall, Seq<Block> cityFloors){
        this.name = name;
        this.floors = floors;
        this.walls = walls;
        this.shallow = shallow;
        this.deep = deep;
        this.cityWall = cityWall;
        this.cityFloors = cityFloors;
    }

    public boolean isBuiltin(){
        return builtin.contains(name);
    }

    public String localized(){
        return isBuiltin() ? Core.bundle.get("fdgen.biome." + name, name) : name;
    }

    /** Содержимое биома строкой (для сравнения настроек превью). */
    public String key(){
        return name + "|" + names(floors) + "|" + names(walls) + "|" + shallow.name + "|" + deep.name + "|" + cityWall.name + "|" + names(cityFloors);
    }

    public Biome copy(String name){
        return new Biome(name, floors.copy(), walls.copy(), shallow, deep, cityWall, cityFloors.copy());
    }

    static Seq<Block> bs(String... names){
        Seq<Block> out = new Seq<>();
        for(String n : names) out.add(b(n));
        return out;
    }

    public static Seq<Biome> defaults(){
        Seq<Block> metal = bs("metal-floor", "metal-floor", "metal-floor-damaged");
        return Seq.with(
            new Biome("grass", bs("grass", "moss", "grass", "dirt", "stone"), bs("pine", "shrubs", "stone-wall"),
                b("shallow-water"), b("deep-water"), b("stone-wall"), metal.copy()),
            new Biome("desert", bs("sand-floor", "darksand", "sand-floor", "dacite", "salt"), bs("sand-wall", "dune-wall"),
                b("sand-water"), b("deep-water"), b("dacite-wall"), metal.copy()),
            new Biome("snow", bs("snow", "ice-snow", "snow", "ice", "stone"), bs("snow-pine", "snow-wall", "ice-wall"),
                b("shallow-water"), b("deep-water"), b("dacite-wall"), metal.copy()),
            new Biome("ash", bs("basalt", "char", "basalt", "magmarock", "hotrock", "dacite"), bs("dacite-wall", "stone-wall"),
                b("tainted-water"), b("deep-tainted-water"), b("stone-wall"), bs("metal-tiles-8", "metal-tiles-9", "metal-tiles-10", "metal-tiles-13")),
            new Biome("erekir", bs("rhyolite", "rough-rhyolite", "carbon-stone", "ferric-stone", "beryllic-stone", "crystalline-stone"),
                bs("rhyolite-wall", "carbon-wall", "ferric-stone-wall", "beryllic-stone-wall"),
                b("arkycite-floor"), b("deep-tainted-water"), b("carbon-wall"), bs("metal-tiles-2", "metal-tiles-5", "metal-tiles-7")),
            new Biome("chaos", GenMap.envFloors(), GenMap.envWalls(),
                b("shallow-water"), b("deep-water"), b("dark-metal"), bs("metal-floor", "metal-floor-2", "metal-floor-4", "metal-tiles-13"))
        );
    }

    public static Seq<Biome> all(){
        if(all == null){
            all = load();
            if(all.isEmpty()) all = defaults();
        }
        return all;
    }

    /** Биом по индексу (с ограничением) + гарантия непустых списков полов. */
    public static Biome get(int index){
        Biome b = all().get(Math.max(0, Math.min(index, all().size - 1)));
        if(b.floors.isEmpty()) b.floors.add(Blocks.stone);
        if(b.cityFloors.isEmpty()) b.cityFloors.add(Blocks.metalFloor);
        return b;
    }

    public static void reset(){
        GenStore.biomesFile().delete();
        Core.settings.remove(legacyKey);
        all = defaults();
    }

    /** biomes.json: массив {name, floors, walls, shallow, deep, cityWall, cityFloors}, блоки - внутренние имена. */
    public static void save(){
        Jval arr = Jval.newArray();
        for(Biome b : all()){
            Jval o = Jval.newObject();
            o.put("name", b.name);
            o.put("floors", nameArray(b.floors));
            o.put("walls", nameArray(b.walls));
            o.put("shallow", b.shallow.name);
            o.put("deep", b.deep.name);
            o.put("cityWall", b.cityWall.name);
            o.put("cityFloors", nameArray(b.cityFloors));
            arr.add(o);
        }
        GenStore.write(GenStore.biomesFile(), arr);
    }

    static String names(Seq<Block> blocks){
        return blocks.toString(",", bl -> bl.name);
    }

    static Jval nameArray(Seq<Block> blocks){
        Jval arr = Jval.newArray();
        for(Block bl : blocks) arr.add(bl.name);
        return arr;
    }

    public static Seq<Biome> load(){
        Seq<Biome> out = new Seq<>();
        Jval json = GenStore.read(GenStore.biomesFile());
        if(json == null){
            //биомы раньше хранились в настройках игры: переносим в файл
            out = loadLegacy();
            if(out.any()){
                all = out;
                save();
                Core.settings.remove(legacyKey);
            }
            return out;
        }
        if(!json.isArray()) return out;
        for(Jval o : json.asArray()){
            if(!o.isObject() || o.getString("name") == null) continue;
            out.add(new Biome(o.getString("name"), list(o.get("floors")), list(o.get("walls")),
                b(o.getString("shallow", "shallow-water")), b(o.getString("deep", "deep-water")), b(o.getString("cityWall", "stone-wall")),
                list(o.get("cityFloors"))));
        }
        return out;
    }

    static Seq<Block> list(Jval arr){
        Seq<Block> out = new Seq<>();
        if(arr == null || !arr.isArray()) return out;
        for(Jval v : arr.asArray()){
            Block bl = v.isString() ? content.block(v.asString()) : null;
            if(bl != null) out.add(bl);
        }
        return out;
    }

    // старый формат в настройках: строка на биом, "name|floors|walls|shallow|deep|cityWall|cityFloors"
    static Seq<Biome> loadLegacy(){
        Seq<Biome> out = new Seq<>();
        for(String line : Core.settings.getString(legacyKey, "").split("\n")){
            String[] p = line.split("\\|", -1);
            if(p.length != 7) continue;
            out.add(new Biome(p[0], list(p[1]), list(p[2]), b(p[3]), b(p[4]), b(p[5]), list(p[6])));
        }
        return out;
    }

    static Seq<Block> list(String s){
        Seq<Block> out = new Seq<>();
        for(String n : s.split(",")){
            Block bl = content.block(n.trim());
            if(bl != null) out.add(bl);
        }
        return out;
    }
}
