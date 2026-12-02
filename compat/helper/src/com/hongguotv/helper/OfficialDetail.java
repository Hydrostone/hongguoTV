package com.hongguotv.helper;

import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 调用官方红果详情接口，拿到数字 vid 列表，供现有播放链路使用。
 */
public final class OfficialDetail {

    private static final String TAG = "HGHELPER";
    private static final String HOST = "api5-normal-sinfonlineb.fqnovel.com";
    private static final String PATH = "/novel/player/multi_video_detail/v1/";
    private static final String IMAGE_SHRINK =
            "W3siaW1hZ2VfdHlwZSI6MywiaW1hZ2Vfd2lkdGgiOjkwMCwic2hyaW5rX3R5cGUiOjN9LHsiaW1hZ2VfdHlwZSI6NCwiaW1hZ2Vfd2lkdGgiOjU0LCJzaHJpbmtfdHlwZSI6NH1d";

    private static String sCdid;

    private OfficialDetail() {
    }

    /** 供兼容性自检使用：返回 {http, bodyLength, hasVideoData}，失败时 http=-1。 */
    public static int[] probe(String seriesId) {
        try {
            Response response = fetch(seriesId);
            boolean data = response.text.contains("\"video_data\"");
            return new int[]{response.code, response.text.length(), data ? 1 : 0};
        } catch (Throwable t) {
            Log.w(TAG, "probe fail: " + t);
            return new int[]{-1, 0, 0};
        }
    }

    public static ArrayList<String> episodeVids(final String seriesId) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            final ArrayList<String>[] out = new ArrayList[1];
            Thread worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    out[0] = episodeVidsBlocking(seriesId);
                }
            }, "hg-official-detail");
            worker.start();
            try {
                worker.join(20000L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            return out[0];
        }
        return episodeVidsBlocking(seriesId);
    }

    private static ArrayList<String> episodeVidsBlocking(String seriesId) {
        try {
            if (seriesId == null || !seriesId.matches("[0-9]{8,24}")) {
                return null;
            }
            Response response = fetch(seriesId);
            Log.i(TAG, "detail code=" + response.code + " len=" + response.text.length());
            if (response.code < 200 || response.code >= 300) {
                Log.e(TAG, "detail http err: " + response.text);
                return null;
            }

            JSONObject root = new JSONObject(response.text);
            JSONObject holder = root.optJSONObject(seriesId);
            if (holder == null && root.optJSONObject("data") != null) {
                holder = root.optJSONObject("data").optJSONObject(seriesId);
            }
            JSONObject data = holder != null ? holder.optJSONObject("video_data") : null;
            if (data == null) {
                Log.e(TAG, "no video_data: " + response.text.substring(0, Math.min(400, response.text.length())));
                return null;
            }
            JSONArray list = data.optJSONArray("video_list");
            if (list == null) {
                list = data.optJSONArray("video_model_list");
            }
            ArrayList<String> vids = new ArrayList<String>();
            if (list != null) {
                for (int i = 0; i < list.length(); i++) {
                    JSONObject item = list.optJSONObject(i);
                    if (item == null) {
                        continue;
                    }
                    String vid = item.optString("vid", item.optString("video_id", ""));
                    if (vid.matches("[0-9]{8,24}")) {
                        vids.add(vid);
                    }
                }
            }
            Log.i(TAG, "detail vids=" + vids.size());
            return vids.isEmpty() ? null : vids;
        } catch (Throwable t) {
            Log.e(TAG, "detail fail: " + t, t);
            return null;
        }
    }

    private static final class Response {
        final int code;
        final String text;

        Response(int code, String text) {
            this.code = code;
            this.text = text;
        }
    }

    private static Response fetch(String seriesId) throws Exception {
        Map base = new LinkedHashMap((Map) field(Class.forName("P0.y1"), null, "a"));
        base.put("cdid", cdid());
        base.put("device_id", DeviceIdentity.deviceId());
        base.put("iid", DeviceIdentity.iid());
        Map params = (Map) callStatic("P0.g0", "b", new Class[]{Map.class}, new Object[]{base});

        JSONObject biz = new JSONObject();
        biz.put("detail_page_version", 0);
        biz.put("disable_digg_stat", false);
        biz.put("disable_video_relate_book", false);
        biz.put("need_all_video_definition", false);
        biz.put("need_mp4_align", false);
        biz.put("screen_width_px", "900");
        biz.put("source", 7);
        biz.put("use_os_player", false);
        biz.put("use_server_dns", false);
        biz.put("image_shrink_datas_str", IMAGE_SHRINK);
        JSONObject body = new JSONObject();
        body.put("biz_param", biz);
        body.put("series_id", seriesId);
        byte[] gzBody = gzip(body.toString().getBytes("UTF-8"));

        // 复用 App 自己的签名器：生成包含 x-gorgon/x-argus/x-ladon 等完整头的请求
        Object signer = field(Class.forName("P0.g0"), null, "a");
        Object r1 = callMethod(signer, "k",
                new Class[]{String.class, LinkedHashMap.class, byte[].class, long.class},
                new Object[]{"https://" + HOST + PATH, new LinkedHashMap(params), gzBody,
                        System.currentTimeMillis()});
        String url = (String) field(r1.getClass(), r1, "a");
        Map signedHeaders = (Map) field(r1.getClass(), r1, "b");
        byte[] bodyBytes = (byte[]) field(r1.getClass(), r1, "c");
        if (bodyBytes == null) {
            bodyBytes = gzBody;
        }

        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(15000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Encoding", "gzip");
        if (signedHeaders != null) {
            for (Object o : signedHeaders.entrySet()) {
                Map.Entry entry = (Map.Entry) o;
                conn.setRequestProperty(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
            }
        }
        OutputStream os = conn.getOutputStream();
        os.write(bodyBytes);
        os.close();

        int code = conn.getResponseCode();
        InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
        return new Response(code, read(is));
    }

    private static synchronized String cdid() {
        if (sCdid == null) {
            sCdid = UUID.randomUUID().toString();
        }
        return sCdid;
    }

    private static Object field(Class<?> clazz, Object target, String name) throws Exception {
        Field f = clazz.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static Object callStatic(String className, String method, Class<?>[] types, Object[] args) throws Exception {
        Method m = Class.forName(className).getDeclaredMethod(method, types);
        m.setAccessible(true);
        return m.invoke(null, args);
    }

    private static Object callMethod(Object target, String method, Class<?>[] types, Object[] args) throws Exception {
        Method m = target.getClass().getDeclaredMethod(method, types);
        m.setAccessible(true);
        return m.invoke(target, args);
    }

    private static byte[] gzip(byte[] data) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        java.util.zip.GZIPOutputStream gz = new java.util.zip.GZIPOutputStream(bos);
        gz.write(data);
        gz.close();
        return bos.toByteArray();
    }

    private static String read(InputStream is) throws Exception {
        if (is == null) {
            return "";
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = is.read(buf)) > 0) {
            bos.write(buf, 0, n);
        }
        is.close();
        return bos.toString("UTF-8");
    }
}
