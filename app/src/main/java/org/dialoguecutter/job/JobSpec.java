package org.dialoguecutter.job;

import android.net.Uri;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Everything one export needs to know. Stored, so that it can continue after a restart. */
public final class JobSpec {
    public String id;
    public Uri movie;
    public String movieName;
    public long movieSize;
    public Uri folder;
    public String folderName;
    public final List<Uri> subtitles = new ArrayList<>();
    public final List<String> subtitleNames = new ArrayList<>();
    /** Indices of the sound tracks to keep, in order. */
    public final List<Integer> sounds = new ArrayList<>();
    public long gapMs;
    public long paddingMs;
    public int height;
    /** Copy the original picture instead of encoding it again. */
    public boolean quick;

    JSONObject toJson() throws JSONException {
        JSONArray subs = new JSONArray();
        for (int i = 0; i < subtitles.size(); i++) {
            subs.put(new JSONObject().put("uri", subtitles.get(i).toString())
                    .put("name", subtitleNames.get(i)));
        }
        return new JSONObject()
                .put("id", id)
                .put("movie", movie.toString())
                .put("movieName", movieName)
                .put("movieSize", movieSize)
                .put("folder", folder.toString())
                .put("folderName", folderName)
                .put("subtitles", subs)
                .put("sounds", new JSONArray(sounds))
                .put("gapMs", gapMs)
                .put("paddingMs", paddingMs)
                .put("height", height)
                .put("quick", quick);
    }

    static JobSpec fromJson(JSONObject o) throws JSONException {
        JobSpec s = new JobSpec();
        s.id = o.getString("id");
        s.movie = Uri.parse(o.getString("movie"));
        s.movieName = o.getString("movieName");
        s.movieSize = o.getLong("movieSize");
        s.folder = Uri.parse(o.getString("folder"));
        s.folderName = o.getString("folderName");
        JSONArray subs = o.getJSONArray("subtitles");
        for (int i = 0; i < subs.length(); i++) {
            s.subtitles.add(Uri.parse(subs.getJSONObject(i).getString("uri")));
            s.subtitleNames.add(subs.getJSONObject(i).getString("name"));
        }
        JSONArray sounds = o.getJSONArray("sounds");
        for (int i = 0; i < sounds.length(); i++) s.sounds.add(sounds.getInt(i));
        s.gapMs = o.getLong("gapMs");
        s.paddingMs = o.getLong("paddingMs");
        s.height = o.getInt("height");
        s.quick = o.getBoolean("quick");
        return s;
    }
}
