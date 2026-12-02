package com.hongguotv.helper;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 按当前设备解析设备标识，替代写死的共用标识。
 * 顺序：本机已保存 -> 官方 App 已注册标识（root） -> 匿名注册 -> 本机派生值。
 *
 * 匿名注册直接实现了注册协议（payload + ttEncrypt），不再依赖上游混淆后的
 * 注册门面类，避免每次上游改混淆结构就失效。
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
    private static final String APP_UA =
            "com.phoenix.read/72232 (Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3)";
    private static final byte[] TT_MAGIC = new byte[]{0x74, 0x63, 0x05, 0x10, 0x00, 0x00};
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

    /** 同步已初始化好的设备参数表，后续请求立即生效。字段名由混淆决定，这里按类型查找。 */
    private static void updateVendorMap(String deviceId, String iid) {
        for (int i = 0; i < 20; i++) {
            try {
                Object map = vendorMapRaw();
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

    private static Object vendorMapRaw() throws Exception {
        Class<?> vendor = Class.forName("P0.y1");
        for (Field f : vendor.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers())) {
                continue;
            }
            if (!Map.class.isAssignableFrom(f.getType())) {
                continue;
            }
            f.setAccessible(true);
            return f.get(null);
        }
        return null;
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

    /** 匿名领取本机设备身份；协议实现与上游 DeviceRegister 保持一致。 */
    private static String[] register() throws Exception {
        Object vendor = vendorMapRaw();
        if (!(vendor instanceof Map)) {
            return null;
        }
        Map device = new LinkedHashMap((Map) vendor);
        device.remove("iid");
        device.remove("device_id");
        long now = System.currentTimeMillis();
        byte[] body = payload(device, now);
        Map reqHeaders = headers(body, device, now);

        HttpURLConnection conn = (HttpURLConnection) new URL(REG_URL).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(15000);
        conn.setDoOutput(true);
        if (reqHeaders != null) {
            for (Object o : reqHeaders.entrySet()) {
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
        Log.i(TAG, "identity register http=" + code + " len=" + text.length());
        if (code < 200 || code >= 300) {
            return null;
        }
        JSONObject json = new JSONObject(text);
        String deviceId = firstNonEmpty(json, "device_id_str", "device_id");
        String iid = firstNonEmpty(json, "install_id_str", "install_id");
        if (valid(deviceId) && valid(iid)) {
            return new String[]{deviceId, iid};
        }
        return null;
    }

    private static byte[] payload(Map device, long now) throws Exception {
        JSONObject header = new JSONObject();
        header.put("display_name", "红果免费短剧");
        header.put("update_version_code", 73932);
        header.put("manifest_version_code", 73932);
        header.put("app_version_minor", "7.3.9.32");
        header.put("aid", 8662);
        header.put("channel", value(device, "channel", "69310258a"));
        header.put("package", "com.phoenix.read");
        header.put("app_version", "7.3.9.32");
        header.put("version_code", 73932);
        header.put("sdk_version", "3.7.0-rc.34-fanqie-xiaoshuo");
        header.put("sdk_target_version", 29);
        header.put("git_hash", "3a88f4e");
        header.put("os", "Android");
        header.put("os_version", value(device, "os_version", "12"));
        header.put("os_api", intValue(device, "os_api", 32));
        header.put("device_model", value(device, "device_type", "AOSP on Intel Platform"));
        header.put("device_brand", value(device, "device_brand", "SAMSUNG"));
        header.put("device_manufacturer", value(device, "device_brand", "Intel"));
        header.put("cpu_abi", value(device, "host_abi", "arm64-v8a"));
        header.put("release_build", "b5e187f");
        header.put("density_dpi", intValue(device, "dpi", 360));
        header.put("display_density", "mdpi");
        header.put("resolution", value(device, "resolution", "1440x2560").replace("*", "x"));
        header.put("language", "zh");
        header.put("timezone", 8);
        header.put("access", "wifi");
        header.put("not_request_sender", 0);
        header.put("carrier", "CHINA MOBILE");
        header.put("mcc_mnc", "46000");
        header.put("rom", "eng.root.20231116.160340");
        header.put("rom_version", value(device, "rom_version", "W528JS release-keys"));
        header.put("cdid", value(device, "cdid", UUID.randomUUID().toString()));
        header.put("sig_hash", "56a962410c494bbaf0b58dba20cae56f");
        header.put("openudid", value(device, "openudid", randomOpenUdid()));
        header.put("clientudid", UUID.randomUUID().toString());
        header.put("ipv6_list", new JSONArray());
        header.put("region", "CN");
        header.put("tz_name", "Asia/Shanghai");
        header.put("tz_offset", 28800);
        header.put("sim_region", "cn");
        header.put("sim_serial_number", new JSONArray());
        header.put("oaid_may_support", false);
        header.put("req_id", UUID.randomUUID().toString());
        header.put("device_platform", "android");
        JSONObject custom = new JSONObject();
        custom.put("account_region_src", "fallback");
        custom.put("host_bit", 64);
        custom.put("account_region", "cn");
        custom.put("dragon_device_type", value(device, "dragon_device_type", "pad"));
        header.put("custom", custom);
        header.put("pre_installed_channel", "");
        header.put("apk_first_install_time", now);
        header.put("is_system_app", 0);
        header.put("sdk_flavor", "china");
        header.put("guest_mode", 0);

        JSONObject root = new JSONObject();
        root.put("magic_tag", "ss_app_log");
        root.put("header", header);
        root.put("_gen_time", now);
        return ttEncrypt(gzip(root.toString().getBytes("UTF-8")));
    }

    private static Map headers(byte[] body, Map device, long now) throws Exception {
        Map headers = new LinkedHashMap();
        String ua = device.get("user_agent") instanceof String ? (String) device.get("user_agent") : "";
        headers.put("User-Agent", ua.isEmpty() ? APP_UA : ua);
        headers.put("Content-Type", "application/octet-stream;tt-data=a");
        headers.put("log-encode-type", "gzip");
        headers.put("x-ss-dp", "8662");
        headers.put("x-ss-req-ticket", Long.toString(now));
        headers.put("x-vc-bdturing-sdk-version", "4.0.3.cn");
        headers.put("lc", "101");
        headers.put("sdk-version", "2");
        headers.put("passport-sdk-version", "5051452");
        headers.put("x-neptune", "-8|50:51:59:30:40:47:49:39");
        headers.put("x-ss-stub", digestHex("MD5", body).toUpperCase());
        return headers;
    }

    /** ttEncrypt：MAGIC || rnd[32] || AES-128-CBC(SHA512(SHA512(rnd)+salt)[0:32], PKCS7(SHA512(data)||data))。 */
    private static byte[] ttEncrypt(byte[] data) throws Exception {
        byte[] rnd = new byte[32];
        new java.security.SecureRandom().nextBytes(rnd);
        byte[] salt = hex("4dd4c2e6b83162090e52b3c7a6733ba41cb2462b829ab58a196b39db57177524"
                + "f49baf7f08e8d68d26a72e37c1a95a2f1f05a51892aef2949732b62a38aadd58");
        byte[] derived = digest("SHA-512", concat(digest("SHA-512", rnd), salt));
        byte[] padded = pkcs7(concat(digest("SHA-512", data), data));
        Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE,
                new SecretKeySpec(Arrays.copyOfRange(derived, 0, 16), "AES"),
                new IvParameterSpec(Arrays.copyOfRange(derived, 16, 32)));
        return concat(TT_MAGIC, rnd, cipher.doFinal(padded));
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
            return String.valueOf(BASE.add(BigInteger.valueOf(Math.abs(seed.hashCode()))));
        }
    }

    private static String regex(String xml, String key) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("<string name=\"" + key + "\">([^<]+)</string>")
                .matcher(xml);
        return m.find() ? m.group(1).trim() : null;
    }

    private static String value(Map device, String key, String fallback) {
        Object v = device.get(key);
        String s = v instanceof String ? (String) v : "";
        return s.trim().isEmpty() ? fallback : s;
    }

    private static int intValue(Map device, String key, int fallback) {
        try {
            return Integer.parseInt(value(device, key, Integer.toString(fallback)));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String firstNonEmpty(JSONObject json, String a, String b) {
        String value = json.optString(a, "");
        if (value == null || value.trim().isEmpty()) {
            value = json.optString(b, "");
        }
        return value == null ? "" : value.trim();
    }

    private static String randomOpenUdid() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    private static byte[] gzip(byte[] data) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        GZIPOutputStream gz = new GZIPOutputStream(out);
        gz.write(data);
        gz.close();
        return out.toByteArray();
    }

    private static byte[] pkcs7(byte[] data) {
        int pad = 16 - data.length % 16;
        byte[] out = Arrays.copyOf(data, data.length + pad);
        for (int i = data.length; i < out.length; i++) {
            out[i] = (byte) pad;
        }
        return out;
    }

    private static byte[] digest(String algorithm, byte[] data) throws Exception {
        return MessageDigest.getInstance(algorithm).digest(data);
    }

    private static String digestHex(String algorithm, byte[] data) throws Exception {
        byte[] digest = digest(algorithm, data);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static byte[] concat(byte[]... parts) {
        int size = 0;
        for (byte[] part : parts) {
            size += part.length;
        }
        byte[] out = new byte[size];
        int at = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, out, at, part.length);
            at += part.length;
        }
        return out;
    }

    private static byte[] hex(String value) {
        int size = value.length() / 2;
        byte[] out = new byte[size];
        for (int i = 0; i < size; i++) {
            out[i] = (byte) Integer.parseInt(value.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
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
