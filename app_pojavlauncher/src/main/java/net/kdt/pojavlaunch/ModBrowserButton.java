package net.kdt.pojavlaunch;

import android.app.AlertDialog;
import android.content.Context;
import android.net.Uri;
import android.util.AttributeSet;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

import com.kdt.mcgui.LauncherMenuButton;

import net.kdt.pojavlaunch.value.launcherprofiles.LauncherProfiles;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashSet;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Menu button that searches Modrinth and installs single Fabric mods. */
public class ModBrowserButton extends LauncherMenuButton {
    private static final String API = "https://api.modrinth.com/v2/";

    public ModBrowserButton(Context context, AttributeSet attrs) {
        super(context, attrs);
        setOnClickListener(v -> askSearch());
    }

    private interface Job { void run() throws Exception; }

    private void background(Job job) {
        new Thread(() -> {
            try { job.run(); }
            catch (Exception e) { toast("Failed: " + e.getMessage()); }
        }).start();
    }

    private void toast(String text) {
        post(() -> Toast.makeText(getContext(), text, Toast.LENGTH_LONG).show());
    }

    private void askSearch() {
        LauncherProfiles.load();
        String id = String.valueOf(LauncherProfiles.getCurrentProfile().lastVersionId);
        Matcher m = Pattern.compile("(1\\.\\d+(\\.\\d+)?|2\\d\\.\\d+(\\.\\d+)?)$").matcher(id);
        EditText name = new EditText(getContext());
        name.setHint("Mod name, e.g. sodium");
        EditText version = new EditText(getContext());
        version.setHint("Minecraft version, e.g. 1.21.1");
        if (m.find()) version.setText(m.group(1));
        LinearLayout box = new LinearLayout(getContext());
        box.setOrientation(LinearLayout.VERTICAL);
        box.addView(name);
        box.addView(version);
        new AlertDialog.Builder(getContext())
                .setTitle("Fabric mods (needs a Fabric profile)")
                .setView(box)
                .setPositiveButton("Search", (d, w) ->
                        search(name.getText().toString().trim(), version.getText().toString().trim()))
                .show();
    }

    private void search(String query, String version) {
        if (version.isEmpty()) { toast("Enter a Minecraft version"); return; }
        background(() -> {
            String facets = "[[\"project_type:mod\"],[\"categories:fabric\"],[\"versions:" + version + "\"]]";
            JSONArray hits = new JSONObject(get(API + "search?limit=30&query=" + Uri.encode(query)
                    + "&facets=" + Uri.encode(facets))).getJSONArray("hits");
            String[] titles = new String[hits.length()];
            String[] ids = new String[hits.length()];
            for (int i = 0; i < hits.length(); i++) {
                titles[i] = hits.getJSONObject(i).getString("title");
                ids[i] = hits.getJSONObject(i).getString("project_id");
            }
            if (ids.length == 0) { toast("No mods found"); return; }
            post(() -> new AlertDialog.Builder(getContext())
                    .setTitle("Tap to install")
                    .setItems(titles, (d, i) -> background(() -> {
                        toast("Downloading " + titles[i]);
                        File mods = new File(Tools.getGameDirPath(LauncherProfiles.getCurrentProfile()), "mods");
                        if (!mods.isDirectory() && !mods.mkdirs()) throw new Exception("No mods folder");
                        install(ids[i], version, mods, new HashSet<>());
                        toast("Installed " + titles[i]);
                    }))
                    .show());
        });
    }

    /** Installs the mod and its required dependencies, replacing the copy installed earlier. */
    private void install(String project, String version, File mods, Set<String> done) throws Exception {
        if (!done.add(project)) return;
        JSONArray list = new JSONArray(get(API + "project/" + project + "/version?loaders="
                + Uri.encode("[\"fabric\"]") + "&game_versions=" + Uri.encode("[\"" + version + "\"]")));
        if (list.length() == 0) throw new Exception("A needed mod has no build for " + version);
        JSONObject release = list.getJSONObject(0);
        JSONArray files = release.getJSONArray("files");
        JSONObject file = files.getJSONObject(0);
        for (int i = 0; i < files.length(); i++)
            if (files.getJSONObject(i).optBoolean("primary")) file = files.getJSONObject(i);
        String fileName = new File(file.getString("filename")).getName();
        File temp = new File(mods, fileName + ".part");
        try (InputStream in = open(file.getString("url")); OutputStream out = new FileOutputStream(temp)) {
            copy(in, out);
        }

        File record = new File(mods, ".conquer-mods.properties");
        Properties installed = new Properties();
        if (record.exists()) try (InputStream in = new FileInputStream(record)) { installed.load(in); }
        String old = installed.getProperty(project);
        if (old != null) new File(mods, old).delete();
        if (!temp.renameTo(new File(mods, fileName))) throw new Exception("Could not save " + fileName);
        installed.setProperty(project, fileName);
        try (OutputStream out = new FileOutputStream(record)) { installed.store(out, null); }

        JSONArray deps = release.getJSONArray("dependencies");
        for (int i = 0; i < deps.length(); i++) {
            JSONObject dep = deps.getJSONObject(i);
            if ("required".equals(dep.optString("dependency_type")) && !dep.isNull("project_id"))
                install(dep.getString("project_id"), version, mods, done);
        }
    }

    private static InputStream open(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestProperty("User-Agent", "inqibrahim-creator/Conquer-Android");
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        return c.getInputStream();
    }

    private static void copy(InputStream in, OutputStream out) throws Exception {
        byte[] buffer = new byte[8192];
        int n;
        while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
    }

    private static String get(String url) throws Exception {
        try (InputStream in = open(url)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            copy(in, out);
            return out.toString("UTF-8");
        }
    }
}
