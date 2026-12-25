package org.dialoguecutter;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.net.Uri;
import android.os.Bundle;
import android.os.Looper;
import android.view.View;
import android.widget.TextView;
import androidx.test.core.app.ApplicationProvider;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.dialoguecutter.cut.Cue;
import org.dialoguecutter.job.Exports;
import org.dialoguecutter.job.JobState;
import org.dialoguecutter.media.MovieInfo;
import org.dialoguecutter.ui.FilmView;
import org.dialoguecutter.ui.MainActivity;
import org.dialoguecutter.ui.Session;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

/**
 * Opens the real screen in every state and size. With SHOTS_DIR set, it also saves pictures there.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class ScreenTest {
    private static final String[][] SIZES = {
        {"tablet-landscape", "w1280dp-h800dp-land-xhdpi"},
        {"tablet-portrait", "w800dp-h1280dp-port-xhdpi"},
        {"phone", "w411dp-h891dp-port-xxhdpi"},
    };

    @After
    public void forget() throws Exception {
        set(Session.class, null, "instance", null);
        set(Exports.class, null, "instance", null);
    }

    static void set(Class<?> c, Object target, String field, Object value) throws Exception {
        Field f = c.getDeclaredField(field);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static MovieInfo info() throws Exception {
        List<MovieInfo.Sound> sounds = new ArrayList<>();
        Constructor<?> sound = MovieInfo.Sound.class.getDeclaredConstructors()[0];
        sound.setAccessible(true);
        sounds.add((MovieInfo.Sound) sound.newInstance(1, MovieInfo.Handling.COPIED, "Chinese, AAC stereo"));
        sounds.add((MovieInfo.Sound) sound.newInstance(2, MovieInfo.Handling.KEPT_UNDECODED, "Chinese, Dolby Digital 5.1"));
        sounds.add((MovieInfo.Sound) sound.newInstance(3, MovieInfo.Handling.COPIED, "English, AAC stereo, Commentary"));
        long duration = 6_732_000_000L;
        long[] keys = new long[1700];
        for (int i = 0; i < keys.length; i++) keys[i] = i * 4_000_000L;
        Constructor<?> c = MovieInfo.class.getDeclaredConstructors()[0];
        c.setAccessible(true);
        return (MovieInfo) c.newInstance(duration, 4_310_000_000L, 1920, 804, "video/avc", 23.976f,
                4_500_000L, sounds, keys, true);
    }

    private static List<Cue> cues() {
        String[] lines = {"我们什么时候出发？", "等雨停了再说吧。", "你昨天去哪儿了？我一直在找你。",
            "没什么，就是随便走走。", "先吃饭，吃完再聊。", "这件事你别告诉别人。"};
        Random r = new Random(3);
        List<Cue> cues = new ArrayList<>();
        long at = 48_000;
        while (at < 6_500_000) {
            int talk = 2 + r.nextInt(16);
            for (int i = 0; i < talk && at < 6_500_000; i++) {
                long length = 900 + r.nextInt(2600);
                cues.add(new Cue(at, at + length, lines[r.nextInt(lines.length)]));
                at += length + r.nextInt(3500);
            }
            at += r.nextInt(4) == 0 ? 20_000 + r.nextInt(70_000) : 5_000 + r.nextInt(22_000);
        }
        return cues;
    }

    private static Session session() {
        return Session.get(ApplicationProvider.getApplicationContext());
    }

    @SuppressWarnings("unchecked")
    private static void load(boolean subtitles, boolean folder) throws Exception {
        Session s = session();
        set(Session.class, s, "movie", Uri.parse("content://movies/1"));
        set(Session.class, s, "movieName", "Rainy Season in Chongqing (2019).mkv");
        set(Session.class, s, "info", info());
        set(Session.class, s, "plan", null);
        if (folder) set(Session.class, s, "folder", Uri.parse(
                "content://com.android.externalstorage.documents/tree/primary%3AMovies%2FShort"));
        if (!subtitles) return;
        Field f = Session.class.getDeclaredField("subtitles");
        f.setAccessible(true);
        Constructor<?> c = Session.Subtitle.class.getDeclaredConstructors()[0];
        c.setAccessible(true);
        String[] names = {"Rainy Season in Chongqing (2019).zh-Hans.srt", "Rainy Season in Chongqing (2019).en.srt"};
        for (int i = 0; i < 2; i++) {
            Session.Subtitle t = (Session.Subtitle) c.newInstance(Uri.parse("content://s/" + i), names[i]);
            t.cues = cues();
            t.encoding = i == 0 ? "GB18030" : "UTF-8";
            ((List<Session.Subtitle>) f.get(s)).add(t);
        }
        set(Session.class, s, "talk", null);
    }

    private static JobState.Builder job() {
        return new JobState.Builder(session().newJob()).plan(session().plan());
    }

    private static void export(JobState state) throws Exception {
        Exports e = Exports.get(ApplicationProvider.getApplicationContext());
        set(Exports.class, e, "state", state);
        set(Exports.class, e, "running", state.status == JobState.Status.RUNNING);
    }

    private static ActivityController<MainActivity> open() {
        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).setup();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        return c;
    }

    private static void shoot(String name) throws Exception {
        String dir = System.getProperty("shots.dir", "");
        MainActivity a = open().get();
        View root = a.getWindow().getDecorView();
        checkTargets(root);
        if (dir.isEmpty()) return;
        FilmView film = a.findViewById(R.id.film);
        if (name.contains("touched")) {
            long now = android.os.SystemClock.uptimeMillis();
            for (int action : new int[] {0, 1}) {
                film.onTouchEvent(android.view.MotionEvent.obtain(now, now, action,
                        film.getWidth() * 0.617f, film.getHeight() * 0.3f, 0));
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle();
        }
        Bitmap b = Bitmap.createBitmap(root.getWidth(), root.getHeight(), Bitmap.Config.ARGB_8888);
        root.draw(new Canvas(b));
        try (FileOutputStream out = new FileOutputStream(new File(dir, name + ".png"))) {
            b.compress(Bitmap.CompressFormat.PNG, 100, out);
        }
    }

    /** Everything that can be pressed is at least 48 dp in both directions and has a name. */
    private static void checkTargets(View v) {
        if (v.getVisibility() != View.VISIBLE) return;
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) checkTargets(g.getChildAt(i));
            return;
        }
        if (!(v instanceof android.widget.Button) && !(v instanceof android.widget.ImageButton)) return;
        float dp = v.getResources().getDisplayMetrics().density;
        String what = v.getResources().getResourceName(Math.max(v.getId(), R.id.root));
        assertTrue(what + " " + v.getWidth() / dp + "x" + v.getHeight() / dp,
                v.getWidth() >= 47 * dp && v.getHeight() >= 47 * dp);
        CharSequence name = v instanceof TextView ? ((TextView) v).getText() : v.getContentDescription();
        assertTrue(what + " has no name", name != null && name.length() > 0);
    }

    private interface State {
        void prepare() throws Exception;
    }

    private void everywhere(String name, State state) throws Exception {
        for (String[] size : SIZES) {
            for (String night : new String[] {"notnight", "night"}) {
                forget();
                ApplicationProvider.getApplicationContext().deleteSharedPreferences("session");
                RuntimeEnvironment.setQualifiers(size[1].replace("-x", "-" + night + "-x"));
                state.prepare();
                shoot(size[0] + "-" + name + (night.equals("night") ? "-dark" : ""));
            }
        }
    }

    @Test
    public void empty() throws Exception {
        everywhere("1-empty", () -> {});
    }

    @Test
    public void movieOnly() throws Exception {
        everywhere("2-movie", () -> load(false, false));
    }

    @Test
    public void ready() throws Exception {
        everywhere("3-ready-touched", () -> load(true, true));
    }

    @Test
    public void working() throws Exception {
        everywhere("4-working", () -> {
            load(true, true);
            export(job().message("Encoding the picture").progress(0.43, 1460).build());
        });
    }

    @Test
    public void finished() throws Exception {
        everywhere("5-finished", () -> {
            load(true, true);
            export(job().status(JobState.Status.DONE).progress(1, -1).result(Arrays.asList(
                    "Rainy Season in Chongqing (2019) (dialogue cut).mp4",
                    "Rainy Season in Chongqing (2019) (dialogue cut).zh-Hans.srt",
                    "Rainy Season in Chongqing (2019) (dialogue cut).en.srt"), "content://x/1").build());
        });
    }

    @Test
    public void failed() throws Exception {
        everywhere("6-failed", () -> {
            load(true, true);
            export(job().status(JobState.Status.FAILED).progress(0.61, -1).message("The storage is full. Free "
                    + "some space and continue; finished work is kept.").details("java.io.IOException").build());
        });
    }

    @Test
    public void largeText() throws Exception {
        RuntimeEnvironment.setFontScale(1.3f);
        everywhere("7-large-text", () -> {
            load(true, true);
            session().setQuick(true);
        });
        RuntimeEnvironment.setFontScale(1f);
    }

    @Test
    public void unusableFiles() throws Exception {
        everywhere("8-unusable", () -> {
            load(true, true);
            set(Session.class, session(), "info", null);
            set(Session.class, session(), "movieError", "This video format is not supported. MP4 and MKV files work best.");
            Session.Subtitle bad = session().subtitles().get(1);
            bad.cues = null;
            bad.error = "No subtitle timings were found. The file has to be SRT.";
        });
    }

    /** Nothing sits under the status bar, the navigation bar or a camera cutout. */
    @Test
    public void systemBarsAreKeptClear() throws Exception {
        for (String[] size : SIZES) {
            forget();
            RuntimeEnvironment.setQualifiers(size[1]);
            load(true, true);
            MainActivity a = open().get();
            View root = a.findViewById(R.id.root);
            root.dispatchApplyWindowInsets(new android.view.WindowInsets.Builder().setInsets(
                    android.view.WindowInsets.Type.systemBars(), android.graphics.Insets.of(60, 100, 60, 140)).build());
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            root.measure(View.MeasureSpec.makeMeasureSpec(root.getWidth(), View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(root.getHeight(), View.MeasureSpec.EXACTLY));
            root.layout(0, 0, root.getWidth(), root.getHeight());
            int[] at = new int[2];
            a.findViewById(R.id.result).getLocationInWindow(at);
            assertTrue(size[0] + " " + at[1], at[1] >= 100 && at[0] >= 60);
            a.findViewById(R.id.primary).getLocationInWindow(at);
            assertTrue(size[0], at[1] + a.findViewById(R.id.primary).getHeight() <= root.getHeight() - 140);
            assertTrue(size[0], at[0] + a.findViewById(R.id.primary).getWidth() <= root.getWidth() - 60);
        }
    }

    @Test
    public void launcherIcon() throws Exception {
        String dir = System.getProperty("shots.dir", "");
        android.graphics.drawable.Drawable icon = ApplicationProvider.getApplicationContext()
                .getDrawable(R.mipmap.ic_launcher);
        Bitmap b = Bitmap.createBitmap(432, 432, Bitmap.Config.ARGB_8888);
        icon.setBounds(0, 0, 432, 432);
        icon.draw(new Canvas(b));
        assertTrue(b.getPixel(216, 40) != 0);
        if (dir.isEmpty()) return;
        try (FileOutputStream out = new FileOutputStream(new File(dir, "launcher-icon.png"))) {
            b.compress(Bitmap.CompressFormat.PNG, 100, out);
        }
    }

    /** Choices outlive the activity, and the process. */
    @Test
    public void choicesSurviveARestart() throws Exception {
        load(false, true);
        session().setGapMs(17_000);
        session().setPaddingMs(3_500);
        session().setQuick(true);
        session().setKept(3, false);
        ActivityController<MainActivity> c = open();
        c.saveInstanceState(new Bundle()).recreate();
        forget();
        Session again = session();
        assertEquals(17_000, again.gapMs());
        assertEquals(3_500, again.paddingMs());
        assertEquals("Rainy Season in Chongqing (2019).mkv", again.movieName());
        assertEquals("Movies/Short", again.folderName());
        set(Session.class, again, "info", info());
        assertTrue(again.isQuick());
        assertEquals(Arrays.asList(1, 2), again.newJob().sounds);
        assertEquals(Collections.emptyList(), again.newJob().subtitles);
    }
}
