package net.kdt.pojavlaunch.modloaders.modpacks.api;

import android.content.Context;
import android.widget.Toast;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.kdt.mcgui.ProgressLayout;

import net.kdt.pojavlaunch.PojavApplication;
import net.kdt.pojavlaunch.R;
import net.kdt.pojavlaunch.Tools;
import net.kdt.pojavlaunch.modloaders.modpacks.models.Constants;
import net.kdt.pojavlaunch.value.launcherprofiles.LauncherProfiles;
import net.kdt.pojavlaunch.value.launcherprofiles.MinecraftProfile;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Installs single mods (and their required dependencies) into the current profile. */
public class ModInstaller {
    private static final String[] PERFORMANCE_MODS = {"sodium", "lithium", "ferrite-core"};

    private final Context mContext;
    private final String mMcVersion;
    private final String mLoader;
    private final File mModsDir;
    private final Set<String> mDone = new HashSet<>();

    private ModInstaller(Context context) throws IOException {
        mContext = context;
        MinecraftProfile profile = LauncherProfiles.getCurrentProfile();
        String id = profile.lastVersionId;
        if (id == null) throw new IOException("Pick a Fabric, Forge, NeoForge or Quilt profile first.");
        String lower = id.toLowerCase();
        if (lower.contains("neoforge")) mLoader = "neoforge";
        else if (lower.contains("forge")) mLoader = "forge";
        else if (lower.contains("quilt")) mLoader = "quilt";
        else if (lower.contains("fabric")) mLoader = "fabric";
        else throw new IOException("This profile has no mod loader. Pick a Fabric, Forge, NeoForge or Quilt profile.");

        File json = new File(Tools.DIR_HOME_VERSION, id + "/" + id + ".json");
        if (!json.isFile()) throw new IOException("Launch this profile once, then try again.");
        JsonObject version = JsonParser.parseString(Tools.read(json.getAbsolutePath())).getAsJsonObject();
        if (!version.has("inheritsFrom")) throw new IOException("Could not tell the Minecraft version of this profile.");
        mMcVersion = version.get("inheritsFrom").getAsString();

        mModsDir = new File(Tools.getGameDirPath(profile), "mods");
        if (!mModsDir.isDirectory() && !mModsDir.mkdirs()) throw new IOException("Could not create the mods folder.");
    }

    public static void installSingle(Context context, int source, String projectId) {
        run(context, installer -> {
            installer.install(source, projectId);
            return "Mod installed";
        });
    }

    public static void installPerformanceMods(Context context) {
        run(context, installer -> {
            List<String> failed = new ArrayList<>();
            for (String slug : PERFORMANCE_MODS) {
                try {
                    installer.install(Constants.SOURCE_MODRINTH, slug);
                } catch (IOException e) {
                    failed.add(slug);
                }
            }
            if (failed.isEmpty()) return "Performance mods installed";
            return "Could not install: " + android.text.TextUtils.join(", ", failed);
        });
    }

    private interface Job {
        String run(ModInstaller installer) throws IOException;
    }

    private static void run(Context context, Job job) {
        ProgressLayout.setProgress(ProgressLayout.INSTALL_MODPACK, 0, R.string.global_waiting);
        PojavApplication.sExecutorService.execute(() -> {
            try {
                String message = job.run(new ModInstaller(context));
                Tools.runOnUiThread(() -> Toast.makeText(context, message, Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                Tools.showErrorRemote(context, R.string.modpack_install_download_failed, e);
            } finally {
                ProgressLayout.clearProgress(ProgressLayout.INSTALL_MODPACK);
            }
        });
    }

    private void install(int source, String projectId) throws IOException {
        if (!mDone.add(source + ":" + projectId)) return;
        if (source == Constants.SOURCE_CURSEFORGE) installCurseforge(projectId);
        else installModrinth(projectId, null);
    }

    private void installModrinth(String projectId, String versionId) throws IOException {
        ApiHandler api = new ApiHandler("https://api.modrinth.com/v2");
        JsonObject version;
        if (versionId != null) {
            version = api.get("version/" + versionId, JsonObject.class);
        } else {
            HashMap<String, Object> query = new HashMap<>();
            // Quilt can also load Fabric mods
            query.put("loaders", mLoader.equals("quilt") ? "[\"quilt\",\"fabric\"]" : "[\"" + mLoader + "\"]");
            query.put("game_versions", "[\"" + mMcVersion + "\"]");
            JsonArray versions = api.get("project/" + projectId + "/version", query, JsonArray.class);
            if (versions == null || versions.size() == 0) throw noMatch(projectId);
            version = versions.get(0).getAsJsonObject();
        }
        if (version == null) throw noMatch(projectId);

        JsonArray files = version.getAsJsonArray("files");
        JsonObject file = files.get(0).getAsJsonObject();
        for (JsonElement element : files) {
            if (element.getAsJsonObject().get("primary").getAsBoolean()) file = element.getAsJsonObject();
        }
        download(version.get("project_id").getAsString(), file.get("url").getAsString(),
                file.get("filename").getAsString(),
                file.getAsJsonObject("hashes").get("sha1").getAsString());

        for (JsonElement element : version.getAsJsonArray("dependencies")) {
            JsonObject dependency = element.getAsJsonObject();
            if (!"required".equals(dependency.get("dependency_type").getAsString())) continue;
            String depProject = dependency.get("project_id").isJsonNull() ? null : dependency.get("project_id").getAsString();
            String depVersion = dependency.get("version_id").isJsonNull() ? null : dependency.get("version_id").getAsString();
            if (depProject != null) {
                // Ask for the build that matches this profile
                install(Constants.SOURCE_MODRINTH, depProject);
            } else if (depVersion != null) {
                installModrinth(null, depVersion);
            }
        }
    }

    private void installCurseforge(String projectId) throws IOException {
        ApiHandler api = new ApiHandler("https://api.curseforge.com/v1",
                mContext.getString(R.string.curseforge_api_key));
        HashMap<String, Object> query = new HashMap<>();
        query.put("gameVersion", mMcVersion);
        query.put("modLoaderType", curseforgeLoader());
        query.put("pageSize", 50);
        JsonObject response = api.get("mods/" + projectId + "/files", query, JsonObject.class);
        if (response == null || response.getAsJsonArray("data").size() == 0) throw noMatch(projectId);

        // Newest file wins
        JsonObject newest = null;
        for (JsonElement element : response.getAsJsonArray("data")) {
            JsonObject file = element.getAsJsonObject();
            if (newest == null || file.get("fileDate").getAsString()
                    .compareTo(newest.get("fileDate").getAsString()) > 0) newest = file;
        }
        if (newest.get("downloadUrl").isJsonNull()) {
            throw new IOException("The author of this mod blocks downloads outside CurseForge.");
        }
        String sha1 = null;
        for (JsonElement element : newest.getAsJsonArray("hashes")) {
            JsonObject hash = element.getAsJsonObject();
            if (hash.get("algo").getAsInt() == 1) sha1 = hash.get("value").getAsString();
        }
        download(projectId, newest.get("downloadUrl").getAsString(), newest.get("fileName").getAsString(), sha1);

        for (JsonElement element : newest.getAsJsonArray("dependencies")) {
            JsonObject dependency = element.getAsJsonObject();
            // 3 means required
            if (dependency.get("relationType").getAsInt() == 3) {
                install(Constants.SOURCE_CURSEFORGE, dependency.get("modId").getAsString());
            }
        }
    }

    private int curseforgeLoader() {
        switch (mLoader) {
            case "forge": return 1;
            case "fabric": return 4;
            case "quilt": return 5;
            default: return 6;
        }
    }

    private IOException noMatch(String projectId) {
        return new IOException("No build of " + projectId + " for " + mLoader + " " + mMcVersion);
    }

    /** Download to a temp file, check it, then replace any older copy of the same project. */
    private void download(String projectKey, String url, String fileName, String sha1) throws IOException {
        fileName = new File(fileName).getName();
        File temp = new File(mModsDir, fileName + ".part");
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            HttpURLConnection connection = (HttpURLConnection) new URL(url.replace(" ", "%20")).openConnection();
            try (InputStream input = connection.getInputStream();
                 OutputStream output = new FileOutputStream(temp)) {
                byte[] buffer = new byte[16384];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    output.write(buffer, 0, read);
                    digest.update(buffer, 0, read);
                }
            } finally {
                connection.disconnect();
            }
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest()) hex.append(String.format("%02x", b & 0xff));
            if (sha1 != null && !sha1.equalsIgnoreCase(hex.toString())) {
                throw new IOException("Download of " + fileName + " was damaged. Try again.");
            }

            File index = new File(mModsDir, ".conquer-mods.json");
            JsonObject installed = index.isFile()
                    ? JsonParser.parseString(Tools.read(index.getAbsolutePath())).getAsJsonObject()
                    : new JsonObject();
            if (installed.has(projectKey)) {
                File old = new File(mModsDir, installed.get(projectKey).getAsString());
                if (old.isFile() && !old.delete()) throw new IOException("Could not remove the old " + old.getName());
            }
            File target = new File(mModsDir, fileName);
            if (!temp.renameTo(target)) throw new IOException("Could not save " + fileName);
            installed.addProperty(projectKey, fileName);
            Tools.write(index.getAbsolutePath(), installed.toString());
        } catch (NoSuchAlgorithmException e) {
            throw new IOException(e);
        } finally {
            if (temp.exists()) temp.delete();
        }
    }
}
