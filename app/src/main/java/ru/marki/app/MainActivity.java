package ru.marki.app;

import android.Manifest;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.core.content.FileProvider;
import androidx.webkit.WebViewAssetLoader;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import org.json.JSONObject;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

public class MainActivity extends Activity {
    private static final int REQ_CAMERA = 1, REQ_FILE = 2;
    private WebView web;
    private PermissionRequest pendingCamera;
    private ValueCallback<Uri[]> chooser;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        web = new WebView(this);
        setContentView(web);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        final WebViewAssetLoader loader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this)).build();
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return loader.shouldInterceptRequest(r.getUrl());
            }
        });
        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(() -> {
                    if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        request.grant(request.getResources());
                    } else {
                        pendingCamera = request;
                        requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
                    }
                });
            }

            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (chooser != null) chooser.onReceiveValue(null);
                chooser = cb;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                startActivityForResult(Intent.createChooser(i, "Выберите файл CSV"), REQ_FILE);
                return true;
            }
        });
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html");
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (code != REQ_CAMERA || pendingCamera == null) return;
        if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) pendingCamera.grant(pendingCamera.getResources());
        else pendingCamera.deny();
        pendingCamera = null;
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        if (code != REQ_FILE || chooser == null) return;
        Uri[] r = null;
        if (result == RESULT_OK && data != null && data.getData() != null) r = new Uri[]{data.getData()};
        chooser.onReceiveValue(r);
        chooser = null;
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("(function(){var c=document.getElementById('cam'),v=document.getElementById('view');"
                + "if(!c.hidden){document.getElementById('camClose').click();return 1}"
                + "if(!v.hidden){v.hidden=true;return 1}return 0})()",
                r -> { if (!"1".equals(r)) finish(); });
    }

    private class Bridge {
        // Асинхронный POST: результат возвращается в JS через window.__http(id, статус, текст).
        @JavascriptInterface
        public void httpPost(String id, String url, String token, String body) {
            request(id, "POST", url, token, body);
        }

        @JavascriptInterface
        public void httpGet(String id, String url) {
            request(id, "GET", url, null, null);
        }

        private void request(final String id, final String method, final String url, final String token, final String body) {
            new Thread(() -> {
                int status = 0;
                String text;
                try {
                    HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                    c.setConnectTimeout(15000);
                    c.setReadTimeout(20000);
                    c.setRequestMethod(method);
                    c.setRequestProperty("Content-Type", "application/json");
                    c.setRequestProperty("Accept", "application/json");
                    if (token != null && !token.isEmpty()) c.setRequestProperty("Authorization", "Bearer " + token);
                    if (body != null) {
                        c.setDoOutput(true);
                        try (OutputStream o = c.getOutputStream()) {
                            o.write(body.getBytes(StandardCharsets.UTF_8));
                        }
                    }
                    status = c.getResponseCode();
                    InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    if (in != null) {
                        byte[] buf = new byte[4096];
                        int n;
                        while ((n = in.read(buf)) > 0 && bo.size() < 300000) bo.write(buf, 0, n);
                    }
                    text = new String(bo.toByteArray(), StandardCharsets.UTF_8);
                } catch (Exception e) {
                    text = "network: " + e.getMessage();
                }
                final String js = "window.__http(" + JSONObject.quote(id) + "," + status + "," + JSONObject.quote(text) + ")";
                runOnUiThread(() -> web.evaluateJavascript(js, null));
            }).start();
        }

        @JavascriptInterface
        public String saveFile(String name, String text) {
            return store(name, text.getBytes(StandardCharsets.UTF_8), name.endsWith(".csv") ? "text/csv" : "text/plain");
        }

        @JavascriptInterface
        public String saveBase64(String name, String b64, String mime) {
            return store(name, Base64.decode(b64, Base64.DEFAULT), mime);
        }

        @JavascriptInterface
        public String shareBase64(String name, String b64, String mime) {
            return send(name, Base64.decode(b64, Base64.DEFAULT), mime);
        }

        // Копия файла в Документы/Марки; существующий файл с тем же именем перезаписывается.
        private String store(String name, byte[] bytes, String mime) {
            try {
                ContentResolver cr = getContentResolver();
                Uri coll = MediaStore.Files.getContentUri("external");
                String rel = Environment.DIRECTORY_DOCUMENTS + "/Марки/";
                Uri uri = null;
                try (Cursor c = cr.query(coll, new String[]{MediaStore.MediaColumns._ID},
                        MediaStore.MediaColumns.DISPLAY_NAME + "=? AND " + MediaStore.MediaColumns.RELATIVE_PATH + "=?",
                        new String[]{name, rel}, null)) {
                    if (c != null && c.moveToFirst()) uri = android.content.ContentUris.withAppendedId(coll, c.getLong(0));
                }
                if (uri == null) {
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                    v.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                    v.put(MediaStore.MediaColumns.RELATIVE_PATH, rel);
                    uri = cr.insert(coll, v);
                }
                if (uri == null) return "нет доступа к папке";
                try (OutputStream o = cr.openOutputStream(uri, "wt")) {
                    o.write(bytes);
                }
                return "ok";
            } catch (Exception e) {
                return String.valueOf(e.getMessage());
            }
        }

        @JavascriptInterface
        public String shareFile(String name, String text) {
            return send(name, text.getBytes(StandardCharsets.UTF_8), "text/csv");
        }

        // Отправка файла в другое приложение (Telegram, диск, почта).
        private String send(String name, byte[] bytes, final String mime) {
            try {
                File dir = new File(getCacheDir(), "share");
                if (!dir.exists()) dir.mkdirs();
                File f = new File(dir, name);
                try (FileOutputStream o = new FileOutputStream(f)) {
                    o.write(bytes);
                }
                final Uri u = FileProvider.getUriForFile(MainActivity.this, "ru.marki.app.files", f);
                runOnUiThread(() -> {
                    Intent i = new Intent(Intent.ACTION_SEND);
                    i.setType(mime);
                    i.putExtra(Intent.EXTRA_STREAM, u);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(i, "Отправить файл"));
                });
                return "ok";
            } catch (Exception e) {
                return String.valueOf(e.getMessage());
            }
        }
    }
}
