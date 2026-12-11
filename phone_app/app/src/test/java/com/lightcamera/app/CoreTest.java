package com.lightcamera.app;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Core.java must behave exactly like lightcore.js, the version tested against
 * the original Python. core_fixture.json is what lightcore.js did; make it
 * again with: node phone_app/tools/make_core_fixture.js
 */
public class CoreTest {
    private static final int W = 64, H = 36;
    private static JSONObject fixture;
    private static List<int[]> frames;
    private static Core.Calibration calibration;

    @BeforeClass
    public static void load() throws Exception {
        try (InputStream in = CoreTest.class.getClassLoader().getResourceAsStream("core_fixture.json")) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int n; (n = in.read(buffer)) > 0; ) bytes.write(buffer, 0, n);
            fixture = new JSONObject(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
        }
        frames = new ArrayList<>();
        JSONArray recipes = fixture.getJSONArray("recipes");
        for (int i = 0; i < recipes.length(); i++) frames.add(draw(recipes.getJSONObject(i)));
        JSONObject c = fixture.getJSONObject("calibration");
        double[] black = doubles(c.getJSONArray("black"));
        double[][] matrix = new double[3][];
        for (int i = 0; i < 3; i++) matrix[i] = doubles(c.getJSONArray("matrix").getJSONArray(i));
        calibration = new Core.Calibration(black, matrix);
    }

    /** The same drawing as make_core_fixture.js, integer arithmetic only. */
    private static int[] draw(JSONObject r) throws Exception {
        int[] f = new int[W * H * 3];
        String type = r.getString("type");
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                int[] c;
                switch (type) {
                    case "solid":
                        c = ints(r.getJSONArray("a"));
                        break;
                    case "split":
                        c = ints(r.getJSONArray(x < r.getInt("at") ? "a" : "b"));
                        break;
                    case "gradient": {
                        int[] a = ints(r.getJSONArray("a")), b = ints(r.getJSONArray("b"));
                        c = new int[3];
                        for (int i = 0; i < 3; i++) c[i] = Math.floorDiv(a[i] * (W - 1 - x) + b[i] * x, W - 1);
                        break;
                    }
                    case "box": {
                        boolean inside = x >= r.getInt("x0") && x < r.getInt("x1") && y >= r.getInt("y0") && y < r.getInt("y1");
                        c = ints(r.getJSONArray(inside ? "b" : "a"));
                        break;
                    }
                    case "bars": {
                        JSONArray colours = r.getJSONArray("colours");
                        c = ints(colours.getJSONArray(x * colours.length() / W));
                        break;
                    }
                    default:
                        throw new IllegalArgumentException(type);
                }
                System.arraycopy(c, 0, f, (y * W + x) * 3, 3);
            }
        }
        return f;
    }

    @Test
    public void extractsLikeTheWebVersion() throws Exception {
        JSONArray extract = fixture.getJSONArray("extract");
        for (int i = 0; i < extract.length(); i++) {
            JSONObject e = extract.getJSONObject(i);
            int[] frame = frames.get(i);
            assertArrayEquals("average of picture " + i, ints(e.getJSONArray("average")), Core.extractAverage(frame));
            assertArrayEquals("dominant of picture " + i, ints(e.getJSONArray("dominant")),
                    Core.extractDominant(frame, 36, 0.3, 0.15));
            int[] calibrated = calibration.apply(frame);
            int[] first = new int[9];
            System.arraycopy(calibrated, 0, first, 0, 9);
            assertArrayEquals("calibrated picture " + i, ints(e.getJSONArray("calibrated")), first);
        }
    }

    @Test
    public void bulbCommandsLikeTheWebVersion() throws Exception {
        JSONArray params = fixture.getJSONArray("params");
        for (int i = 0; i < params.length(); i++) {
            JSONObject p = params.getJSONObject(i);
            String made;
            if (p.has("rgb")) {
                int[] rgb = ints(p.getJSONArray("rgb"));
                made = Core.rgbParams(rgb[0], rgb[1], rgb[2]);
            } else {
                double[] white = doubles(p.getJSONArray("white"));
                made = Core.whiteParams(white[0], white[1]);
            }
            sameJson("params " + i, p.getJSONObject("out"), new JSONObject(made));
        }
    }

    @Test
    public void syncSendsLikeTheWebVersion() throws Exception {
        JSONArray runs = fixture.getJSONArray("runs");
        for (int r = 0; r < runs.length(); r++) {
            JSONObject run = runs.getJSONObject(r);
            final double[] now = {0};
            final List<String> sent = new ArrayList<>();
            final List<Double> times = new ArrayList<>();
            Core.Sync sync = new Core.Sync(p -> {
                sent.add(p);
                times.add(now[0]);
            }, () -> true, 0.5, () -> now[0]);
            JSONObject options = run.getJSONObject("options");
            sync.whiteOnly = options.getBoolean("whiteOnly");
            if (options.getBoolean("calibrated")) sync.calibration = calibration;

            JSONArray steps = run.getJSONArray("steps"), shown = run.getJSONArray("shown");
            int k = 0;
            for (int i = 0; i < steps.length(); i++) {
                JSONObject step = steps.getJSONObject(i);
                now[0] = Math.round((now[0] + step.getDouble("after")) * 1000) / 1000.0;
                if (step.has("hold")) {
                    sync.hold(step.getDouble("hold"));
                    continue;
                }
                int[] out = sync.handle(frames.get(step.getInt("frame")));
                String where = "run " + r + " step " + i;
                if (shown.isNull(k)) assertNull(where, out);
                else assertArrayEquals(where, ints(shown.getJSONArray(k)), out);
                k++;
            }
            JSONArray expected = run.getJSONArray("sent");
            for (int i = 0; i < Math.min(expected.length(), sent.size()); i++) {
                JSONObject e = expected.getJSONObject(i);
                assertEquals("run " + r + " send " + i + " time", e.getDouble("at"), times.get(i), 1e-9);
                sameJson("run " + r + " send " + i, e.getJSONObject("params"), new JSONObject(sent.get(i)));
            }
            assertEquals("run " + r + " number of sends", expected.length(), sent.size());
        }
    }

    @Test
    public void showSendsMusicColours() {
        final List<String> sent = new ArrayList<>();
        final double[] now = {0};
        Core.Sync sync = new Core.Sync(sent::add, () -> true, 0.5, () -> now[0]);
        sync.show(new int[] {255, 0, 0});
        now[0] = 0.2;
        sync.show(new int[] {0, 0, 255});  // too soon after the last one
        now[0] = 0.6;
        sync.show(new int[] {0, 0, 255});
        assertEquals(2, sent.size());
        sync.whiteOnly = true;
        now[0] = 1.2;
        sync.show(new int[] {128, 128, 128});
        assertEquals(3, sent.size());
        assertEquals(true, sent.get(2).contains("\"temp\""));
    }

    private static void sameJson(String where, JSONObject expected, JSONObject actual) throws Exception {
        assertEquals(where + " keys", keys(expected), keys(actual));
        for (Iterator<String> it = expected.keys(); it.hasNext(); ) {
            String key = it.next();
            Object e = expected.get(key);
            if (e instanceof Boolean) assertEquals(where + " " + key, e, actual.get(key));
            else assertEquals(where + " " + key, expected.getDouble(key), actual.getDouble(key), 1e-9);
        }
    }

    private static List<String> keys(JSONObject o) {
        List<String> out = new ArrayList<>();
        for (Iterator<String> it = o.keys(); it.hasNext(); ) out.add(it.next());
        java.util.Collections.sort(out);
        return out;
    }

    private static int[] ints(JSONArray a) throws Exception {
        int[] out = new int[a.length()];
        for (int i = 0; i < out.length; i++) out[i] = a.getInt(i);
        return out;
    }

    private static double[] doubles(JSONArray a) throws Exception {
        double[] out = new double[a.length()];
        for (int i = 0; i < out.length; i++) out[i] = a.getDouble(i);
        return out;
    }
}
