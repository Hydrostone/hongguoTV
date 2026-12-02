package com.hongguotv.helper;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.security.MessageDigest;

/**
 * 启动时校对官方红果 App：版本、签名证书、签名实现与详情接口是否仍兼容。
 * 结果写入 files/official_compat.json，并在不兼容时提示一次。
 */
public final class OfficialCompat {

    private static final String TAG = "HGCOMPAT";
    private static final String OFFICIAL_PKG = "com.phoenix.read";
    private static final int BASE_VERSION_CODE = 74532;
    private static final String BASE_VERSION_NAME = "7.4.5.32";
    private static final String CANARY_SERIES = "7678620970638134334";
    private static final long INTERVAL = 24L * 60L * 60L * 1000L;

    private OfficialCompat() {
    }

    public static void onStart(final Context context) {
        if (context == null) {
            return;
        }
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    check(context.getApplicationContext());
                } catch (Throwable t) {
                    Log.e(TAG, "check fail: " + t, t);
                }
            }
        }, "hg-official-compat");
        worker.setDaemon(true);
        worker.start();
    }

    private static void check(Context ctx) throws Exception {
        SharedPreferences prefs = ctx.getSharedPreferences("hg_compat", Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        long last = prefs.getLong("last", 0L);
        if (now >= last && now - last < INTERVAL) {
            return;
        }
        prefs.edit().putLong("last", now).apply();

        JSONObject report = new JSONObject();
        report.put("checked_at", now);
        int versionCode = -1;
        String versionName = "";
        String cert = "";
        PackageInfo info = officialInfo(ctx);
        if (info != null) {
            versionCode = info.versionCode;
            versionName = info.versionName;
            cert = certificate(info);
        }
        boolean upgraded = versionCode > 0
                && (versionCode != BASE_VERSION_CODE || !BASE_VERSION_NAME.equals(versionName));
        boolean certChanged = cert.length() > 0 && !cert.equals(BASELINE_CERT);

        int[] probe = OfficialDetail.probe(CANARY_SERIES);
        boolean interfaceOk = probe[0] == 200 && probe[1] > 0 && probe[2] == 1;

        report.put("official_installed", versionCode > 0);
        report.put("version_code", versionCode);
        report.put("version_name", versionName);
        report.put("baseline_version_code", BASE_VERSION_CODE);
        report.put("baseline_version_name", BASE_VERSION_NAME);
        report.put("upgraded", upgraded);
        report.put("cert_sha256", cert);
        report.put("cert_changed", certChanged);
        report.put("probe_http", probe[0]);
        report.put("probe_length", probe[1]);
        report.put("probe_has_video_data", probe[2] == 1);
        report.put("interface_ok", interfaceOk);
        Log.i(TAG, "official version=" + versionName + "(" + versionCode + ")"
                + " upgraded=" + upgraded
                + " certChanged=" + certChanged
                + " probe=" + probe[0] + "/" + probe[1] + "/" + probe[2]);

        File file = new File(ctx.getFilesDir(), "official_compat.json");
        FileOutputStream out = new FileOutputStream(file);
        try {
            out.write(report.toString(2).getBytes("UTF-8"));
        } finally {
            out.close();
        }

        if (upgraded || certChanged || !interfaceOk) {
            String key = "warned_" + versionCode;
            if (!prefs.getBoolean(key, false)) {
                prefs.edit().putBoolean(key, true).apply();
                toast(ctx, upgraded
                        ? "官方红果已升级，兼容层需要校对（详情页仍可正常使用）"
                        : "官方接口校验失败，兼容层可能需更新");
            }
        }
    }

    /** 优先用公开 PackageManager；受包可见性限制时改走系统包管理器。 */
    private static PackageInfo officialInfo(Context ctx) {
        long flags = android.os.Build.VERSION.SDK_INT >= 28
                ? android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
                : android.content.pm.PackageManager.GET_SIGNATURES;
        try {
            return ctx.getPackageManager().getPackageInfo(OFFICIAL_PKG, (int) flags);
        } catch (Throwable ignored) {
        }
        try {
            Class<?> globals = Class.forName("android.app.AppGlobals");
            java.lang.reflect.Method get = globals.getDeclaredMethod("getPackageManager");
            get.setAccessible(true);
            Object ipm = get.invoke(null);
            java.lang.reflect.Method query = ipm.getClass().getMethod(
                    "getPackageInfo", String.class, long.class, int.class);
            return (PackageInfo) query.invoke(ipm, OFFICIAL_PKG, flags, 0);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String certificate(PackageInfo info) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                return info.signingInfo == null ? ""
                        : sha256(info.signingInfo.getApkContentsSigners()[0].toByteArray());
            }
            return info.signatures == null ? "" : sha256(info.signatures[0].toByteArray());
        } catch (Throwable t) {
            return "";
        }
    }

    private static String sha256(byte[] data) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    private static void toast(final Context ctx, final String text) {
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try {
                    Toast.makeText(ctx, text, Toast.LENGTH_LONG).show();
                } catch (Throwable ignored) {
                }
            }
        });
    }

    /** 官方红果 7.4.5.32 安装包签名证书 SHA-256。 */
    private static final String BASELINE_CERT =
            "1fe01f1425c72dc1cd158e05cb696cb9fc17259a70f9d233fc48e8e42e6510ec";
}
