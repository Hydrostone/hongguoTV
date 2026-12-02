package com.hongguotv.helper;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.BufferedReader;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;

/**
 * 按当前设备解析设备标识，替代写死的共用标识。
 * 顺序：本机已保存 -> 官方 App 已注册标识（root） -> 匿名注册 -> 本机派生值。
 */
public final class DeviceIdentity {

    private static final String TAG = "HGHELPER";
    private static final String PREFS = "hg_identity";
    private static final String OFFICIAL_PKG = "com.phoenix.read";
    private static final String OFFICIAL_PREFS =
            "/data/data/" + OFFICIAL_PKG + "/shared_prefs/applog_stats.xml";
    private static final String REG_URL =
            "https://log5-applog-lf.fqnovel.com/service/2/device_register/"
                    + "?tt_data=a&cronet_version=8d40f833_2026-03-03&ttnet_version=4.2.243.31-douyin&use_store_region_cookie=1";
    private static final BigInteger SPAN = BigInteger.valueOf(9000000000000000L);
    private static final BigInteger BASE = BigInteger.valueOf(1000000000000000L);

    private static String sDeviceId;
    private static String sIid;
    private static boolean sResolving;

    private DeviceIdentity() {
    }

    public static synchronized String deviceId() {
        ensure();
        return sDeviceId;
    }

    public static synchronized String iid() {
        ensure();
        return sIid;
    }

    private static void ensure() {
        if (sDeviceId != null) {
            return;
        }
        Context ctx = appContext();
        if (ctx != null) {
            SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String d = p.getString("device_id", null);
            String i = p.getString("iid", null);
            if (valid(d) && valid(i)) {
                sDeviceId = d;
                sIid = i;
                Log.i(TAG, "identity stored device_id=" + d + " iid=" + i);
                return;
            }
        }
        sDeviceId = derive(seed(ctx), "device_id");
        sIid = derive(seed(ctx), "install_id");
        Log.i(TAG, "identity provisional device_id=" + sDeviceId + " iid=" + sIid);
        resolveAsync();
    }

    private static void resolveAsync() {
        synchronized (DeviceIdentity.class) {
            if (sResolving) {
                return;
            }
            sResolving = true;
        }
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String[] official = readOfficialIdentity();
                    if (official != null) {
                        apply(official[0], official[1], "official");
                        return;
                    }
                    String[] registered = register();
                    if (registered != null) {
                        apply(registered[0], registered[1], "registered");
                    } else {
                        Log.w(TAG, "identity register failed, keep provisional");
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "identity resolve fail: " + t, t);
                }
            }
        }, "hg-identity");
        worker.setDaemon(true);
        worker.start();
    }

    private static synchronized void apply(String deviceId, String iid, String source) {
        sDeviceId = deviceId;
        sIid = iid;
        Context ctx = appContext();
        if (ctx != null) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString("device_id", deviceId)
                    .putString("iid", iid)
                    .apply();
        }
        updateVendorMap(deviceId, iid);
        Log.i(TAG, "identity " + source + " device_id=" + deviceId + " iid=" + iid);
    }

    /** 同步已初始化好的 P0.y1.a，后续请求立即生效。 */
    private static void updateVendorMap(String deviceId, String iid) {
        for (int i = 0; i < 20; i++) {
            try {
                Class<?> y1 = Class.forName("P0.y1");
                Field f = y1.getDeclaredField("a");
                f.setAccessible(true);
                Object map = f.get(null);
                if (map instanceof Map) {
                    ((Map) map).put("device_id", deviceId);
                    ((Map) map).put("iid", iid);
                    Log.i(TAG, "identity vendor map updated");
                    return;
                }
            } catch (Throwable ignored) {
            }
            try {
                Thread.sleep(100L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** 读取官方 App 已注册的设备身份，需要 root；失败返回 null。 */
    private static String[] readOfficialIdentity() {
        Process process = null;
        try {
            process = Runtime.getRuntime().exec(new String[]{"su", "-c", "cat " + OFFICIAL_PREFS});
            boolean finished = process.waitFor(5, TimeUnit.SECONDS);
            if (!finished) {
                process.destroy();
                Log.w(TAG, "official identity read timeout");
                return null;
            }
            if (process.exitValue() != 0) {
                return null;
            }
            String xml = readAll(process.getInputStream());
            String device = regex(xml, "device_id");
            String iid = regex(xml, "install_id");
            if (iid == null) {
                iid = regex(xml, "iid");
            }
            if (valid(device) && valid(iid)) {
                return new String[]{device, iid};
            }
        } catch (Throwable t) {
            Log.i(TAG, "official identity unavailable: " + t);
        } finally {
            if (process != null) {
                process.destroy();
            }
        }
        return null;
    }

    /** 走 App 自带的注册实现，匿名领取本机设备身份。 */
    private static String[] register() throws Exception {
        Object y1Map = field(null, Class.forName("P0.y1"), "a");
        if (!(y1Map instanceof LinkedHashMap)) {
            return null;
        }
        LinkedHashMap device = new LinkedHashMap((Map) y1Map);
        device.remove("iid");
        device.remove("device_id");
        byte[] body = (byte[]) callStatic("P0.G", "c", new Class[]{LinkedHashMap.class}, new Object[]{device});
        if (body == null || body.length == 0) {
            return null;
        }
        Map headers = (Map) callStatic("P0.G", "a",
                new Class[]{byte[].class, LinkedHashMap.class}, new Object[]{body, device});

        HttpURLConnection conn = (HttpURLConnection) new URL(REG_URL).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(15000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Accept-Encoding", "identity");
        if (headers != null) {
            for (Object o : headers.entrySet()) {
                Map.Entry entry = (Map.Entry) o;
                conn.setRequestProperty(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
            }
        }
        OutputStream os = conn.getOutputStream();
        os.write(body);
        os.close();

        int code = conn.getResponseCode();
        byte[] raw = readBytes((code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream());
        String text = decode(raw, conn.getContentEncoding());
        List<String> cookies = new ArrayList<String>();
        Map<String, List<String>> fields = conn.getHeaderFields();
        if (fields != null) {
            for (Map.Entry<String, List<String>> entry : fields.entrySet()) {
                if (entry.getKey() != null && "Set-Cookie".equalsIgnoreCase(entry.getKey())) {
                    cookies.addAll(entry.getValue());
                }
            }
        }
        Log.i(TAG, "identity register http=" + code + " len=" + text.length());
        if (code < 200 || code >= 300) {
            return null;
        }
        Object f = callStatic("P0.G", "b",
                new Class[]{String.class, List.class}, new Object[]{text, cookies});
        if (f == null) {
            return null;
        }
        String deviceId = (String) field(f, f.getClass(), "a");
        String iid = (String) field(f, f.getClass(), "b");
        if (valid(deviceId) && valid(iid)) {
            return new String[]{deviceId, iid};
        }
        return null;
    }

    private static String seed(Context ctx) {
        String androidId = "";
        if (ctx != null) {
            try {
                androidId = Settings.Secure.getString(ctx.getContentResolver(), Settings.Secure.ANDROID_ID);
            } catch (Throwable ignored) {
            }
        }
        return (androidId == null ? "" : androidId)
                + "|" + Build.FINGERPRINT + "|" + Build.MODEL + "|" + Build.DEVICE
                + "|" + Build.MANUFACTURER + "|" + android.os.Process.myUid();
    }

    private static boolean valid(String value) {
        return value != null && value.matches("[1-9][0-9]{0,29}");
    }

    private static String derive(String seed, String salt) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((salt + "|" + seed).getBytes("UTF-8"));
            BigInteger n = new BigInteger(1, digest).mod(SPAN).add(BASE);
            return n.toString();
        } catch (Throwable t) {
            return String.valueOf(1000000000000000L + (Math.abs(seed.hashCode() + salt.hashCode()) % 8000000000000000L));
        }
    }

    private static String regex(String text, String key) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("<string name=\"" + key + "\">([0-9]{1,30})</string>")
                .matcher(text);
        return m.find() ? m.group(1) : null;
    }

    private static String readAll(InputStream is) throws Exception {
        return new String(readBytes(is), "UTF-8");
    }

    private static byte[] readBytes(InputStream is) throws Exception {
        if (is == null) {
            return new byte[0];
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) {
            bos.write(buf, 0, n);
        }
        is.close();
        return bos.toByteArray();
    }

    private static String decode(byte[] data, String encoding) throws Exception {
        if (data == null || data.length == 0) {
            return "";
        }
        if (encoding != null && encoding.toLowerCase().contains("gzip")) {
            return new String(readBytes(new GZIPInputStream(new ByteArrayInputStream(data))), "UTF-8");
        }
        return new String(data, "UTF-8");
    }

    private static Object field(Object target, Class<?> clazz, String name) throws Exception {
        Field f = clazz.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static Object callStatic(String className, String method, Class<?>[] types, Object[] args) throws Exception {
        Method m = Class.forName(className).getDeclaredMethod(method, types);
        m.setAccessible(true);
        return m.invoke(null, args);
    }

    private static Context appContext() {
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Method current = activityThread.getDeclaredMethod("currentApplication");
            current.setAccessible(true);
            return (Context) current.invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }
}
