package app.taulu.tv.core;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;

/** org.json için küçük yardımcılar + atomik dosya yazımı. */
public final class Json {
    private Json() { }

    public static JSONObject copy(JSONObject o) {
        if (o == null) return null;
        try { return new JSONObject(o.toString()); } catch (JSONException e) { return new JSONObject(); }
    }

    /** dst içine src'yi derinlemesine birleştirir (JSONObject alanlar özyinelemeli, diğerleri üzerine yazılır). */
    public static void deepMerge(JSONObject dst, JSONObject src) {
        Iterator<String> it = src.keys();
        while (it.hasNext()) {
            String k = it.next();
            Object sv = src.opt(k);
            Object dv = dst.opt(k);
            if (sv instanceof JSONObject && dv instanceof JSONObject) deepMerge((JSONObject) dv, (JSONObject) sv);
            else put(dst, k, sv);
        }
    }

    /** Sığ birleştirme: src'nin üst düzey alanları dst'ye yazılır. */
    public static void assign(JSONObject dst, JSONObject src) {
        Iterator<String> it = src.keys();
        while (it.hasNext()) { String k = it.next(); put(dst, k, src.opt(k)); }
    }

    public static void put(JSONObject o, String k, Object v) {
        try { o.put(k, v == null ? JSONObject.NULL : v); } catch (JSONException ignored) { }
    }

    public static JSONObject obj(Object... kv) {
        JSONObject o = new JSONObject();
        for (int i = 0; i + 1 < kv.length; i += 2) put(o, (String) kv[i], kv[i + 1]);
        return o;
    }

    public static JSONArray arr() { return new JSONArray(); }

    public static String readFile(File f) {
        if (!f.exists()) return null;
        try (InputStream in = new FileInputStream(f)) { return readAll(in); } catch (IOException e) { return null; }
    }

    public static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        return new String(bo.toByteArray(), StandardCharsets.UTF_8);
    }

    public static void writeFileAtomic(File f, String text) {
        File dir = f.getParentFile();
        if (dir != null && !dir.exists()) dir.mkdirs();
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        } catch (IOException e) { return; }
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f); }
    }
}
