package mindustry.client.fallen.mapgen;

import arc.*;
import arc.struct.*;
import arc.util.serialization.*;
import mindustry.content.*;
import mindustry.world.*;
import mindustry.world.blocks.environment.*;
import mindustry.world.meta.*;
import arc.util.*;

import static mindustry.Vars.*;

/**
 * Пресет руд: правила (по порядку, раньше = приоритетнее) - руды, ресурсные полы/стены, вулканы.
 * Редактируется в OreDialog, хранится в terrain-gen/ores.json.
 */
public class OrePreset{
    static final ObjectSet<String> builtin = ObjectSet.with("serpulo", "erekir", "vents");
    private static Seq<OrePreset> all;

    /** Что ставит правило: руда (оверлей), руда в стене, пятно ресурсного пола, ресурсная стена, вулканы. */
    public enum Kind{
        ore(false), wallOre(true), floor(false), wall(true), vent(false);

        /** ставится на краевые стены, а не на пол */
        public final boolean onWall;

        Kind(boolean onWall){
            this.onWall = onWall;
        }
    }

    /** Ресурсный пол: даёт жидкость или предмет (вода, нефть, крио, песок, аркицит...), не руда и не вулкан. */
    public static boolean resourceFloor(Block b){
        return b instanceof Floor f && !(f instanceof OreBlock) && !f.isOverlay() && !(f instanceof SteamVent) && !f.isAir() &&
            !(f instanceof ColoredFloor) && (f.liquidDrop != null || f.itemDrop != null);
    }

    /** Ресурсная стена: из неё дробитель скал добывает песок. */
    public static boolean resourceWall(Block b){
        return b instanceof StaticWall && b.attributes.get(Attribute.sand) > 0f;
    }

    /**
     * Вулкан в правиле: в списке один (первый), вид при генерации подбирается под пол -
     * по функционалу все вулканы одинаковые (пар 1), отличаются только видом.
     */
    public static Block ventBlock(){
        return content.blocks().find(b -> b instanceof SteamVent sv && sv.parent instanceof Floor);
    }

    /** Что можно выбрать в правиле: руды, ресурсные полы и стены, вулканы. */
    public static boolean placeable(Block b){
        return b instanceof OreBlock || resourceFloor(b) || resourceWall(b) || (b != null && b == ventBlock());
    }

    public static class Rule{
        /** руда (в полу или в стене), ресурсный пол или ресурсная стена - см. Kind */
        public Block ore;
        /** процент подходящей поверхности под эту руду (у вулканов - их количество): случайно от amount до amountTo */
        public float amount, amountTo;
        /** размер жил (масштаб шума) от scale до scaleTo: при разнице генерируются жилы нескольких размеров сразу */
        public float scale, scaleTo;
        /** на каких полах (руда в полу) или стенах (руда в стене) может быть; пусто = на любых */
        public Seq<Block> surfaces;
        /** false - "только на" surfaces, true - "кроме" surfaces (что короче перечислить) */
        public boolean exclude;
        /** сколько пятен оставить (самые крупные); 0 - без ограничений */
        public int patches;

        public Rule(Block ore, float amount, float scale, Seq<Block> surfaces){
            this.ore = ore;
            this.amount = amountTo = amount;
            this.scale = scaleTo = scale;
            this.surfaces = surfaces;
        }

        public @Nullable Kind kind(){
            if(ore instanceof OreBlock o) return o.wallOre ? Kind.wallOre : Kind.ore;
            if(ore instanceof SteamVent) return Kind.vent;
            if(resourceWall(ore)) return Kind.wall;
            if(resourceFloor(ore)) return Kind.floor;
            return null;
        }

        /** поверхности - стены (иначе полы) */
        public boolean wall(){
            Kind k = kind();
            return k != null && k.onWall;
        }

        Rule copy(){
            Rule r = new Rule(ore, amount, scale, surfaces.copy());
            r.amountTo = amountTo;
            r.scaleTo = scaleTo;
            r.exclude = exclude;
            r.patches = patches;
            return r;
        }
    }

    public String name;
    public Seq<Rule> rules;

    public OrePreset(String name, Seq<Rule> rules){
        this.name = name;
        this.rules = rules;
    }

    public boolean isBuiltin(){
        return builtin.contains(name);
    }

    public String localized(){
        return isBuiltin() ? Core.bundle.get("fdgen.ores." + name, name) : name;
    }

    public OrePreset copy(String name){
        Seq<Rule> r = new Seq<>();
        for(Rule rule : rules) r.add(rule.copy());
        return new OrePreset(name, r);
    }

    /** Содержимое пресета строкой (для сравнения настроек превью). */
    public String key(){
        return toJson().toString(Jval.Jformat.plain);
    }

    static Rule rule(Block ore, float amount, float scale){
        return new Rule(ore, amount, scale, new Seq<>());
    }

    public static Seq<OrePreset> defaults(){
        return Seq.with(
            new OrePreset("serpulo", Seq.with(
                rule(Blocks.oreCopper, 3.5f, 14), rule(Blocks.oreLead, 3f, 14), rule(Blocks.oreCoal, 2f, 14),
                rule(Blocks.oreTitanium, 1.8f, 14), rule(Blocks.oreScrap, 1f, 14), rule(Blocks.oreThorium, 0.8f, 14)
            )),
            new OrePreset("erekir", Seq.with(
                rule(Blocks.wallOreBeryllium, 20f, 10), rule(Blocks.wallOreGraphite, 12f, 10), rule(Blocks.wallOreTungsten, 8f, 10),
                rule(Blocks.wallOreThorium, 4f, 10),
                rule(Blocks.oreBeryllium, 3f, 14), rule(Blocks.oreTungsten, 1.5f, 14), rule(Blocks.oreCrystalThorium, 0.6f, 14)
            )),
            new OrePreset("vents", Seq.with(ventRule(6, 10)))
        );
    }

    /** Правило "вулканы": от min до max штук (на каждую симметричную копию). */
    public static Rule ventRule(float min, float max){
        Rule r = new Rule(ventBlock(), min, 0f, new Seq<>());
        r.amountTo = max;
        return r;
    }

    public static Seq<OrePreset> all(){
        if(all == null){
            all = load();
            if(all.isEmpty()) all = defaults();
        }
        return all;
    }

    /** Включённые пресеты по маске (бит i = пресет i), по порядку списка - раньше в списке = приоритетнее. */
    public static Seq<OrePreset> selected(int mask){
        Seq<OrePreset> out = new Seq<>();
        for(int i = 0; i < Math.min(all().size, 31); i++){
            if((mask & (1 << i)) != 0) out.add(all().get(i));
        }
        return out;
    }

    /** Маска после удаления пресета index: его бит пропадает, старшие сдвигаются вниз. */
    public static int removeBit(int mask, int index){
        int low = mask & ((1 << index) - 1), high = (mask >>> (index + 1)) << index;
        return low | high;
    }

    /** Содержимое включённых пресетов строкой (для сравнения настроек превью). */
    public static String key(int mask){
        StringBuilder sb = new StringBuilder();
        for(OrePreset p : selected(mask)) sb.append(p.key());
        return sb.toString();
    }

    public static OrePreset get(int index){
        return all().get(Math.max(0, Math.min(index, all().size - 1)));
    }

    public static void reset(){
        GenStore.oresFile().delete();
        all = defaults();
    }

    // ---------------------------------------------------------------- ores.json

    Jval toJson(){
        Jval o = Jval.newObject();
        o.put("name", name);
        Jval arr = Jval.newArray();
        for(Rule r : rules){
            Jval j = Jval.newObject();
            j.put("ore", r.ore.name);
            j.put("amount", r.amount);
            j.put("amountTo", r.amountTo);
            j.put("scale", r.scale);
            j.put("scaleTo", r.scaleTo);
            j.put("surfaces", Biome.nameArray(r.surfaces));
            j.put("exclude", r.exclude);
            j.put("patches", r.patches);
            arr.add(j);
        }
        o.put("rules", arr);
        return o;
    }

    public static void save(){
        Jval arr = Jval.newArray();
        for(OrePreset p : all()) arr.add(p.toJson());
        GenStore.write(GenStore.oresFile(), arr);
    }

    public static Seq<OrePreset> load(){
        Seq<OrePreset> out = new Seq<>();
        Jval json = GenStore.read(GenStore.oresFile());
        if(json == null || !json.isArray()) return out;
        for(Jval o : json.asArray()){
            if(!o.isObject() || o.getString("name") == null) continue;
            Seq<Rule> rules = new Seq<>();
            Jval arr = o.get("rules");
            if(arr != null && arr.isArray()){
                for(Jval j : arr.asArray()){
                    Block ore = j.isObject() ? content.block(j.getString("ore", "")) : null;
                    if(ore instanceof SteamVent) ore = ventBlock();
                    if(ore == null || !placeable(ore)) continue;
                    Rule r = new Rule(ore, j.getFloat("amount", 1f), j.getFloat("scale", 14f), Biome.list(j.get("surfaces")));
                    r.amountTo = j.getFloat("amountTo", r.amount);
                    r.scaleTo = j.getFloat("scaleTo", r.scale);
                    r.exclude = j.getBool("exclude", false);
                    r.patches = Math.max(0, j.getInt("patches", 0));
                    rules.add(r);
                }
            }
            //старый формат: вулканы отдельным разделом пресета -> правило
            int vents = o.getInt("vents", 0);
            if(vents > 0){
                Rule v = new Rule(ventBlock(), vents, 0f, Biome.list(o.get("ventSurfaces")));
                v.exclude = o.getBool("ventExclude", false);
                rules.add(v);
            }
            out.add(new OrePreset(o.getString("name"), rules));
        }
        return out;
    }
}
