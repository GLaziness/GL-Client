package mindustry.client.fallen.mapgen;

import arc.files.*;
import arc.util.*;
import arc.util.serialization.*;
import arc.util.serialization.Jval.*;

import java.lang.reflect.*;

import static mindustry.Vars.*;

/** JSON-файлы генератора ландшафта: dataDirectory/terrain-gen/{biomes,ores,settings}.json */
public class GenStore{
    public static Fi dir(){
        return dataDirectory.child("terrain-gen");
    }

    public static Fi biomesFile(){
        return dir().child("biomes.json");
    }

    public static Fi oresFile(){
        return dir().child("ores.json");
    }

    public static Fi settingsFile(){
        return dir().child("settings.json");
    }

    public static @Nullable Jval read(Fi file){
        if(!file.exists()) return null;
        try{
            return Jval.read(file.readString());
        }catch(Throwable e){
            Log.err("Failed to read " + file, e);
            return null;
        }
    }

    public static void write(Fi file, Jval value){
        try{
            file.writeString(value.toString(Jformat.formatted));
        }catch(Throwable e){
            Log.err("Failed to write " + file, e);
        }
    }

    /** Раздел settings.json (у генератора ландшафта и окна руд свои разделы). */
    public static @Nullable Jval section(String name){
        Jval json = read(settingsFile());
        return json != null && json.isObject() ? json.get(name) : null;
    }

    /** Записывает раздел settings.json, не трогая остальные. */
    public static void writeSection(String name, Jval value){
        Jval json = read(settingsFile());
        if(json == null || !json.isObject()) json = Jval.newObject();
        json.put(name, value);
        write(settingsFile(), json);
    }

    /** Публичные нестатические поля int/float/boolean/enum -> объект JSON. */
    public static Jval fields(Object obj){
        Jval out = Jval.newObject();
        for(Field f : obj.getClass().getFields()){
            if(Modifier.isStatic(f.getModifiers())) continue;
            try{
                Class<?> t = f.getType();
                if(t == int.class) out.put(f.getName(), f.getInt(obj));
                else if(t == float.class) out.put(f.getName(), f.getFloat(obj));
                else if(t == boolean.class) out.put(f.getName(), f.getBoolean(obj));
                else if(t.isEnum()) out.put(f.getName(), ((Enum<?>)f.get(obj)).name());
            }catch(IllegalAccessException ignored){}
        }
        return out;
    }

    /** Обратно в поля; отсутствующие и битые значения не трогаются. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void readFields(@Nullable Jval json, Object obj){
        if(json == null || !json.isObject()) return;
        for(Field f : obj.getClass().getFields()){
            if(Modifier.isStatic(f.getModifiers()) || !json.has(f.getName())) continue;
            Jval v = json.get(f.getName());
            try{
                Class<?> t = f.getType();
                if(t == int.class && v.isNumber()) f.setInt(obj, v.asInt());
                else if(t == float.class && v.isNumber()) f.setFloat(obj, v.asFloat());
                else if(t == boolean.class && v.isBoolean()) f.setBoolean(obj, v.asBool());
                else if(t.isEnum() && v.isString()) f.set(obj, Enum.valueOf((Class<Enum>)t, v.asString()));
            }catch(Throwable ignored){}
        }
    }
}
