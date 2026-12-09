package nl.thuis.papier;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import org.json.JSONArray;
import java.nio.charset.StandardCharsets;

/** Praat met de API van Paperless-ngx. Alle methodes blokkeren: nooit op de UI-thread. */
final class Api {
    private final SharedPreferences prefs;
    private volatile String lastBase;

    Api(Context context) {
        prefs = context.getSharedPreferences("papier", Context.MODE_PRIVATE);
    }

    SharedPreferences prefs() { return prefs; }

    boolean loggedIn() { return !prefs.getString("token", "").isEmpty(); }

    void forgetBase() { lastBase = null; }

    static String clean(String url) {
        String u = url.trim();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        if (!u.isEmpty() && !u.startsWith("http://") && !u.startsWith("https://")) u = "http://" + u;
        return u;
    }

    /** Zoekt welk adres nu bereikbaar is (thuis of onderweg). Stuurt daarbij geen token mee. */
    private String base() throws IOException {
        String known = lastBase;
        String[] candidates = {known, prefs.getString("url", ""), prefs.getString("url2", "")};
        for (String candidate : candidates) {
            if (candidate == null || candidate.isEmpty()) continue;
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(candidate + "/api/").openConnection();
                c.setConnectTimeout(3500);
                c.setReadTimeout(5000);
                c.setInstanceFollowRedirects(false);
                c.getResponseCode();
                c.disconnect();
                lastBase = candidate;
                return candidate;
            } catch (IOException ignored) {
                lastBase = null;
            }
        }
        throw new IOException("Server niet bereikbaar. Zit je op het thuisnetwerk of staat Tailscale aan?");
    }

    HttpURLConnection open(String path) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(base() + path).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(60000);
        c.setInstanceFollowRedirects(false);
        String token = prefs.getString("token", "");
        if (!token.isEmpty()) c.setRequestProperty("Authorization", "Token " + token);
        return c;
    }

    static void check(HttpURLConnection c) throws IOException {
        int code = c.getResponseCode();
        if (code >= 200 && code < 300) return;
        if (code == 401 || code == 403) throw new IOException("Niet toegestaan (" + code + "). Log opnieuw in.");
        throw new IOException("Paperless gaf foutcode " + code);
    }

    static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[65536];
        int n;
        while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
    }

    static String text(InputStream in) throws IOException {
        try (InputStream stream = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            copy(stream, out);
            return out.toString("UTF-8");
        }
    }

    String get(String path) throws IOException {
        HttpURLConnection c = open(path);
        check(c);
        return text(c.getInputStream());
    }

    String login(String user, String password) throws Exception {
        prefs.edit().remove("token").apply();
        HttpURLConnection c = open("/api/token/");
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        String body = new JSONObject().put("username", user).put("password", password).toString();
        try (OutputStream out = c.getOutputStream()) {
            out.write(body.getBytes(StandardCharsets.UTF_8));
        }
        if (c.getResponseCode() == 400) throw new IOException("Gebruikersnaam of wachtwoord klopt niet.");
        check(c);
        return new JSONObject(text(c.getInputStream())).getString("token");
    }

    /** Wijzigt een document of geeft het nieuwe document terug. Alleen PATCH, alleen documenten. */
    String patch(String path, String json) throws IOException {
        HttpURLConnection c = open(path);
        c.setRequestMethod("PATCH");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        try (OutputStream out = c.getOutputStream()) {
            out.write(json.getBytes(StandardCharsets.UTF_8));
        }
        check(c);
        return text(c.getInputStream());
    }

    private static void field(ByteArrayOutputStream out, String boundary, String name, String value) throws IOException {
        out.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value + "\r\n")
                .getBytes(StandardCharsets.UTF_8));
    }

    /** Het bestand gaat altijd mee. Titel, labels en dergelijke alleen als je ze zelf hebt ingevuld (meta mag null zijn). */
    void upload(File file, String name, JSONObject meta) throws IOException {
        String boundary = "----papier" + System.nanoTime();
        ByteArrayOutputStream fields = new ByteArrayOutputStream();
        if (meta != null) {
            String title = meta.optString("title", "").trim();
            if (!title.isEmpty()) field(fields, boundary, "title", title.replaceAll("[\\r\\n]", " "));
            JSONArray tags = meta.optJSONArray("tags");
            for (int i = 0; tags != null && i < tags.length(); i++) field(fields, boundary, "tags", String.valueOf(tags.optInt(i)));
            if (meta.optInt("correspondent", 0) > 0) field(fields, boundary, "correspondent", String.valueOf(meta.optInt("correspondent")));
            if (meta.optInt("document_type", 0) > 0) field(fields, boundary, "document_type", String.valueOf(meta.optInt("document_type")));
        }
        byte[] head = (fields.toString("UTF-8") + "--" + boundary + "\r\nContent-Disposition: form-data; name=\"document\"; filename=\""
                + name.replaceAll("[\"\\r\\n]", "_") + "\"\r\nContent-Type: application/octet-stream\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8);
        byte[] tail = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
        HttpURLConnection c = open("/api/documents/post_document/");
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        c.setFixedLengthStreamingMode(head.length + file.length() + tail.length);
        try (OutputStream out = c.getOutputStream(); InputStream in = new FileInputStream(file)) {
            out.write(head);
            copy(in, out);
            out.write(tail);
        }
        check(c);
        c.disconnect();
    }
}
