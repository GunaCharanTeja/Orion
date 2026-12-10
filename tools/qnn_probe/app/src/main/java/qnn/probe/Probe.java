package qnn.probe;

import ai.onnxruntime.*;
import android.app.Activity;
import android.os.Bundle;
import android.system.Os;
import android.util.Log;
import java.io.*;
import java.nio.FloatBuffer;
import java.util.*;

public class Probe extends Activity {
    static final String T = "QNNPROBE";

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        new Thread(this::run).start();
    }

    byte[] asset(String n) throws IOException {
        try (InputStream in = getAssets().open(n); ByteArrayOutputStream o = new ByteArrayOutputStream()) {
            byte[] buf = new byte[65536]; int r;
            while ((r = in.read(buf)) > 0) o.write(buf, 0, r);
            return o.toByteArray();
        }
    }

    void run() {
        try {
            String lib = getApplicationInfo().nativeLibraryDir;
            Os.setenv("ADSP_LIBRARY_PATH", lib + ";/vendor/dsp/cdsp;/vendor/lib/rfsa/adsp;/system/lib/rfsa/adsp;/vendor/dsp", true);
            Os.setenv("LD_LIBRARY_PATH", lib + ":/vendor/lib64:/system/lib64", true);
            Log.i(T, "native dir " + lib);
            Log.i(T, "files: " + String.join(",", new File(lib).list()));
            OrtEnvironment env = OrtEnvironment.getEnvironment();
            String[][] cases = {
                {"htp", "libQnnHtp.so", "q_160.onnx", "160x96 int8", "0"},
                {"htp", "libQnnHtp.so", "q_320.onnx", "320x180 int8", "0"},
                {"htp", "libQnnHtp.so", "f_160.onnx", "160x96 fp16", "1"},
                {"htp", "libQnnHtp.so", "f_320.onnx", "320x180 fp16", "1"},
                {"gpu", "libQnnGpu.so", "f_160.onnx", "160x96 float", "0"},
                {"gpu", "libQnnGpu.so", "f_320.onnx", "320x180 float", "0"},
            };
            for (String[] c : cases) {
                try {
                    int w = c[2].contains("160") ? 160 : 320, h = c[2].contains("160") ? 96 : 180;
                    OrtSession.SessionOptions so = new OrtSession.SessionOptions();
                    Map<String, String> opt = new HashMap<>();
                    opt.put("backend_path", c[1]);
                    if (c[0].equals("htp")) {
                        opt.put("htp_arch", "68");
                        opt.put("htp_performance_mode", "burst");
                        opt.put("enable_htp_fp16_precision", c[4]);
                    }
                    so.addConfigEntry("session.disable_cpu_ep_fallback", "1");
                    so.addQnn(opt);
                    long t0 = System.nanoTime();
                    OrtSession s = env.createSession(asset(c[2]), so);
                    double prep = (System.nanoTime() - t0) / 1e6;
                    float[] data = new float[6 * h * w];
                    Random r = new Random(3);
                    for (int i = 0; i < data.length; i++) data[i] = r.nextFloat();
                    OnnxTensor in = OnnxTensor.createTensor(env, FloatBuffer.wrap(data), new long[]{1, 6, h, w});
                    Map<String, OnnxTensor> inputs = Collections.singletonMap("x", in);
                    for (int i = 0; i < 5; i++) s.run(inputs).close();
                    double[] ms = new double[30];
                    for (int i = 0; i < ms.length; i++) {
                        long a2 = System.nanoTime();
                        s.run(inputs).close();
                        ms[i] = (System.nanoTime() - a2) / 1e6;
                    }
                    Arrays.sort(ms);
                    Log.i(T, String.format(Locale.US, "RESULT %s %s: median %.2f ms, best %.2f ms, worst %.2f ms (setup %.0f ms)", c[0], c[3], ms[15], ms[0], ms[29], prep));
                    in.close(); s.close(); so.close();
                } catch (Throwable e) {
                    Log.i(T, "FAILED " + c[0] + " " + c[3] + ": " + e);
                }
            }
            Log.i(T, "DONE");
        } catch (Throwable e) {
            Log.e(T, "probe failed", e);
        }
    }
}
