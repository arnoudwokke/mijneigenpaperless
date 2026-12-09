package nl.thuis.papier;

import android.annotation.SuppressLint;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.res.Configuration;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.IntentSenderRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.webkit.WebViewAssetLoader;

import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions;
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning;
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/** De schermen staan in assets/index.html; deze klasse doet netwerk, scannen, delen en de wachtrij. */
public class MainActivity extends AppCompatActivity {
    private static final String HOST = "appassets.androidplatform.net";
    private static final String START = "https://" + HOST + "/assets/index.html";
    private static final Pattern THUMB = Pattern.compile("/thumb/(\\d+)");
    // Statisch, zodat het opnieuw opbouwen van het scherm geen tweede upload start.
    private static final ExecutorService UPLOADS = Executors.newSingleThreadExecutor();
    private static final ExecutorService FILES = Executors.newSingleThreadExecutor();

    private final ExecutorService network = Executors.newFixedThreadPool(3);
    private Api api;
    private WebView web;
    private File queue;
    private File metaDir;

    private final ActivityResultLauncher<IntentSenderRequest> scanResult =
            registerForActivityResult(new ActivityResultContracts.StartIntentSenderForResult(), result -> {
                GmsDocumentScanningResult scan = GmsDocumentScanningResult.fromActivityResultIntent(result.getData());
                if (result.getResultCode() != RESULT_OK || scan == null || scan.getPdf() == null) return;
                String stamp = new SimpleDateFormat("yyyy-MM-dd HH.mm", Locale.ROOT).format(new Date());
                enqueue(Arrays.asList(scan.getPdf().getUri()), "Scan " + stamp + ".pdf", pendingMeta);
            });

    private final ActivityResultLauncher<String[]> pickResult =
            registerForActivityResult(new ActivityResultContracts.OpenMultipleDocuments(), uris -> {
                if (uris != null && !uris.isEmpty()) enqueue(uris, null, pendingMeta);
            });

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle state) {
        api = new Api(this);
        applyTheme(api.prefs().getString("theme", "system"));
        super.onCreate(state);
        queue = new File(getFilesDir(), "queue");
        queue.mkdirs();
        metaDir = new File(getFilesDir(), "queue-meta");
        metaDir.mkdirs();

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(ContextCompat.getColor(this, R.color.bg));
        web = new WebView(this);
        root.addView(web);
        setContentView(root);

        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        WindowInsetsControllerCompat bars = WindowCompat.getInsetsController(getWindow(), root);
        bars.setAppearanceLightStatusBars(!dark);
        bars.setAppearanceLightNavigationBars(!dark);
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            Insets i = insets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout() | WindowInsetsCompat.Type.ime());
            view.setPadding(i.left, i.top, i.right, i.bottom);
            return WindowInsetsCompat.CONSUMED;
        });

        WebViewAssetLoader assets = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setAllowFileAccess(false);
        web.getSettings().setAllowContentAccess(false);
        web.setBackgroundColor(0);
        web.addJavascriptInterface(new Bridge(), "Native");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri url = request.getUrl();
                if (HOST.equals(url.getHost()) && url.getPath() != null) {
                    java.util.regex.Matcher m = THUMB.matcher(url.getPath());
                    if (m.matches()) return thumbnail(m.group(1));
                }
                return assets.shouldInterceptRequest(url);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                // De bridge is alleen voor onze eigen schermen: nergens anders heen navigeren.
                return !HOST.equals(request.getUrl().getHost());
            }
        });
        web.loadUrl(START);

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                web.evaluateJavascript("window.app ? app.back() : false", handled -> {
                    if (!"true".equals(handled)) moveTaskToBack(true);
                });
            }
        });

        if (state == null) handleShare(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleShare(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        api.forgetBase();
        sendQueue();
    }

    @Override
    protected void onDestroy() {
        network.shutdown();
        web.destroy();
        web = null;
        super.onDestroy();
    }

    private static void applyTheme(String theme) {
        AppCompatDelegate.setDefaultNightMode("dark".equals(theme) ? AppCompatDelegate.MODE_NIGHT_YES
                : "light".equals(theme) ? AppCompatDelegate.MODE_NIGHT_NO
                : AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM);
    }

    private void js(String script) {
        runOnUiThread(() -> {
            if (web != null) web.evaluateJavascript("window.app && " + script, null);
        });
    }

    private WebResourceResponse thumbnail(String id) {
        try {
            HttpURLConnection c = api.open("/api/documents/" + id + "/thumb/");
            Api.check(c);
            return new WebResourceResponse(c.getContentType(), null, c.getInputStream());
        } catch (IOException e) {
            return new WebResourceResponse("text/plain", "utf-8", 404, "Niet gevonden", null,
                    new ByteArrayInputStream(new byte[0]));
        }
    }

    @SuppressWarnings("deprecation")
    private void handleShare(Intent intent) {
        String action = intent.getAction();
        List<Uri> uris = new ArrayList<>();
        if (Intent.ACTION_SEND.equals(action)) {
            Uri uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (uri != null) uris.add(uri);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> list = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) uris.addAll(list);
        } else {
            return;
        }
        // Alleen content://-bestanden: een andere app mag ons niet naar eigen privébestanden laten wijzen.
        uris.removeIf(u -> u == null || !"content".equals(u.getScheme())
                || (getPackageName() + ".files").equals(u.getAuthority()));
        if (uris.isEmpty()) {
            Toast.makeText(this, "Hier zit geen bestand bij", Toast.LENGTH_LONG).show();
        } else {
            enqueue(uris, null, null);
        }
    }

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && c.getString(0) != null) return c.getString(0);
        } catch (RuntimeException ignored) {
            // Niet elke app geeft een naam mee.
        }
        String type = getContentResolver().getType(uri);
        if ("application/pdf".equals(type)) return "Document.pdf";
        if ("image/png".equals(type)) return "Afbeelding.png";
        if (type != null && type.startsWith("image/")) return "Foto.jpg";
        return "Document.txt";
    }

    /** Eerst een eigen kopie maken: de toegang tot een gedeeld bestand is tijdelijk. */
    private void enqueue(List<Uri> uris, String forcedName, String metaJson) {
        pendingMeta = null;
        JSONObject meta = null;
        try {
            if (metaJson != null && !metaJson.isEmpty()) meta = new JSONObject(metaJson);
        } catch (org.json.JSONException ignored) {
            // Kapotte details: dan gaat het bestand gewoon zonder.
        }
        // Eén titel voor meerdere bestanden zou ze allemaal hetzelfde noemen.
        if (meta != null && uris.size() > 1) meta.remove("title");
        final JSONObject details = meta;
        FILES.execute(() -> {
            int added = 0;
            for (Uri uri : uris) {
                String name = forcedName != null ? forcedName : displayName(uri);
                name = name.replaceAll("[/\\\\]", "_");
                if (name.length() > 80) name = name.substring(name.length() - 80);
                File part = new File(queue, System.nanoTime() + ".part");
                try (InputStream in = getContentResolver().openInputStream(uri);
                     OutputStream out = new FileOutputStream(part)) {
                    if (in == null) throw new IOException("leeg");
                    Api.copy(in, out);
                } catch (IOException | RuntimeException e) {
                    part.delete();
                    continue;
                }
                File target = new File(queue, System.nanoTime() + "__" + name);
                if (part.renameTo(target)) {
                    added++;
                    if (details != null) {
                        try (OutputStream out = new FileOutputStream(new File(metaDir, target.getName()))) {
                            out.write(details.toString().getBytes("UTF-8"));
                        } catch (IOException ignored) {
                            // Zonder details versturen is beter dan niet versturen.
                        }
                    }
                }
            }
            int count = added;
            if (count < uris.size()) {
                runOnUiThread(() -> Toast.makeText(this, "Niet elk bestand kon worden gelezen", Toast.LENGTH_LONG).show());
            }
            if (count > 0) {
                js("app.added(" + count + ")");
                sendQueue();
            }
        });
    }

    private volatile String pendingMeta;

    private File[] pending() {
        File[] files = queue.listFiles((dir, name) -> name.contains("__"));
        if (files == null) return new File[0];
        Arrays.sort(files);
        return files;
    }

    private void reportQueue(String error) {
        js("app.queue(" + pending().length + "," + JSONObject.quote(error) + ")");
    }

    private void sendQueue() {
        UPLOADS.execute(() -> {
            String error = "";
            if (api.loggedIn()) {
                int sent = 0;
                for (File file : pending()) {
                    reportQueue("");
                    try {
                        JSONObject meta = null;
                        File sidecar = new File(metaDir, file.getName());
                        if (sidecar.isFile()) {
                            try (InputStream in = new java.io.FileInputStream(sidecar)) {
                                meta = new JSONObject(Api.text(in));
                            } catch (Exception ignored) {
                                // Kapot: zonder details versturen.
                            }
                        }
                        api.upload(file, file.getName().substring(file.getName().indexOf("__") + 2), meta);
                        file.delete();
                        sidecar.delete();
                        sent++;
                    } catch (IOException e) {
                        error = String.valueOf(e.getMessage());
                    }
                }
                if (sent > 0) js("app.sent(" + sent + ")");
            }
            reportQueue(error);
        });
    }

    private void openDocument(int id, boolean share) {
        network.execute(() -> {
            try {
                HttpURLConnection c = api.open("/api/documents/" + id + "/download/");
                Api.check(c);
                String type = c.getContentType() == null ? "application/pdf" : c.getContentType().split(";")[0];
                String ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(type);
                File dir = new File(getCacheDir(), "open");
                dir.mkdirs();
                File file = new File(dir, "document-" + id + "." + (ext == null ? "pdf" : ext));
                try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(file)) {
                    Api.copy(in, out);
                }
                Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".files", file);
                Intent intent = new Intent(share ? Intent.ACTION_SEND : Intent.ACTION_VIEW);
                if (share) {
                    intent.setType(type).putExtra(Intent.EXTRA_STREAM, uri);
                    intent.setClipData(ClipData.newRawUri("", uri));
                } else {
                    intent.setDataAndType(uri, type);
                }
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                runOnUiThread(() -> {
                    try {
                        startActivity(share ? Intent.createChooser(intent, "Delen") : intent);
                    } catch (ActivityNotFoundException e) {
                        Toast.makeText(this, "Geen app gevonden om dit te openen", Toast.LENGTH_LONG).show();
                    }
                    js("app.opened()");
                });
            } catch (IOException e) {
                runOnUiThread(() -> Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show());
                js("app.opened()");
            }
        });
    }

    private final class Bridge {
        @JavascriptInterface
        public String settings() {
            try {
                return new JSONObject()
                        .put("url", api.prefs().getString("url", ""))
                        .put("url2", api.prefs().getString("url2", ""))
                        .put("theme", api.prefs().getString("theme", "system"))
                        .put("loggedIn", api.loggedIn())
                        .toString();
            } catch (org.json.JSONException e) {
                return "{}";
            }
        }

        @JavascriptInterface
        public void login(String url, String url2, String user, String password, String token) {
            network.execute(() -> {
                try {
                    api.prefs().edit().putString("url", Api.clean(url)).putString("url2", Api.clean(url2))
                            .remove("token").apply();
                    api.forgetBase();
                    String key = token.trim().isEmpty() ? api.login(user, password) : token.trim();
                    api.prefs().edit().putString("token", key).apply();
                    try {
                        api.get("/api/documents/?page_size=1");
                    } catch (IOException e) {
                        api.prefs().edit().remove("token").apply();
                        throw e;
                    }
                    js("app.loggedIn('')");
                    sendQueue();
                } catch (Exception e) {
                    js("app.loggedIn(" + JSONObject.quote(String.valueOf(e.getMessage())) + ")");
                }
            });
        }

        @JavascriptInterface
        public void logout() {
            api.prefs().edit().remove("token").apply();
        }

        @JavascriptInterface
        public void patch(int request, String path, String json) {
            // Alleen een bestaand document wijzigen, niets anders.
            if (!path.matches("/api/documents/\\d+/")) return;
            network.execute(() -> {
                try {
                    js("app.reply(" + request + ",true," + JSONObject.quote(api.patch(path, json)) + ")");
                } catch (IOException e) {
                    js("app.reply(" + request + ",false," + JSONObject.quote(String.valueOf(e.getMessage())) + ")");
                }
            });
        }

        @JavascriptInterface
        public void get(int request, String path) {
            if (!path.startsWith("/api/")) return;
            network.execute(() -> {
                try {
                    js("app.reply(" + request + ",true," + JSONObject.quote(api.get(path)) + ")");
                } catch (IOException e) {
                    js("app.reply(" + request + ",false," + JSONObject.quote(String.valueOf(e.getMessage())) + ")");
                }
            });
        }

        @JavascriptInterface
        public void scan(String metaJson) {
            pendingMeta = metaJson;
            runOnUiThread(() -> {
                GmsDocumentScannerOptions options = new GmsDocumentScannerOptions.Builder()
                        .setGalleryImportAllowed(true)
                        .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_PDF)
                        .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
                        .build();
                GmsDocumentScanning.getClient(options).getStartScanIntent(MainActivity.this)
                        .addOnSuccessListener(sender -> scanResult.launch(new IntentSenderRequest.Builder(sender).build()))
                        .addOnFailureListener(e -> Toast.makeText(MainActivity.this,
                                "Scanner niet beschikbaar: " + e.getMessage(), Toast.LENGTH_LONG).show());
            });
        }

        @JavascriptInterface
        public void pick(boolean imagesOnly, String metaJson) {
            pendingMeta = metaJson;
            runOnUiThread(() -> pickResult.launch(imagesOnly
                    ? new String[]{"image/*"} : new String[]{"application/pdf", "image/*", "text/plain"}));
        }

        @JavascriptInterface
        public void retry() {
            api.forgetBase();
            sendQueue();
        }

        @JavascriptInterface
        public void discardQueue() {
            UPLOADS.execute(() -> {
                for (File file : pending()) { file.delete(); new File(metaDir, file.getName()).delete(); }
                reportQueue("");
            });
        }

        @JavascriptInterface
        public void queueStatus() {
            reportQueue("");
        }

        @JavascriptInterface
        public void open(int id, boolean share) {
            openDocument(id, share);
        }

        @JavascriptInterface
        public void theme(String theme) {
            api.prefs().edit().putString("theme", theme).apply();
            runOnUiThread(() -> applyTheme(theme));
        }
    }
}
