package org.dialoguecutter.ui;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;
import androidx.annotation.Nullable;
import androidx.media3.common.util.UnstableApi;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.LongConsumer;
import org.dialoguecutter.R;
import org.dialoguecutter.cut.CutPlan;
import org.dialoguecutter.cut.Span;
import org.dialoguecutter.cut.Srt;
import org.dialoguecutter.job.ExportEngine;
import org.dialoguecutter.job.Exports;
import org.dialoguecutter.job.JobState;
import org.dialoguecutter.media.MovieInfo;

/** The app's only screen. It shows a {@link Session} and an export, and owns neither. */
@UnstableApi
public final class MainActivity extends Activity implements Session.Observer, Exports.Observer {
    private static final int PICK_MOVIE = 1;
    private static final int PICK_SUBTITLES = 2;
    private static final int PICK_FOLDER = 3;
    private static final int GAP_SLIDER_MIN_S = 2;
    private static final int GAP_SLIDER_MAX_S = 60;
    private static final int PADDING_SLIDER_MAX = 20;

    private static final String TOUCH_HINT =
            "The marks on the film are spoken lines. Touch the film to read them.";

    private static final int DIALOG_NONE = 0;
    private static final int DIALOG_GAP = 1;
    private static final int DIALOG_PADDING = 2;
    private static final int DIALOG_HEIGHT = 3;
    private static final int DIALOG_CUSTOM_HEIGHT = 4;
    private static final int DIALOG_DISCARD = 5;

    private Session session;
    private Exports exports;
    @Nullable private JobState job;

    private FilmView film;
    private TextView result;
    private TextView resultDetail;
    private TextView readout;
    private Button primary;
    private Runnable primaryAction = () -> {};
    private boolean showTrace;
    private String shownSubtitles = "";
    private String shownSounds = "";
    private String shownFiles = "";

    private int openDialog = DIALOG_NONE;
    @Nullable private AlertDialog dialog;
    @Nullable private EditText dialogInput;

    @Override
    protected void onCreate(@Nullable Bundle state) {
        super.onCreate(state);
        session = Session.get(this);
        exports = Exports.get(this);
        setContentView(R.layout.activity_main);
        drawBehindSystemBars();

        film = findViewById(R.id.film);
        result = findViewById(R.id.result);
        resultDetail = findViewById(R.id.result_detail);
        readout = findViewById(R.id.readout);
        primary = findViewById(R.id.primary);

        film.setOnTouchTimeListener(this::showTouched);
        primary.setOnClickListener(v -> primaryAction.run());
        onClick(R.id.choose_movie, this::pickMovie);
        onClick(R.id.add_subtitles, this::pickSubtitles);
        onClick(R.id.choose_folder, this::pickFolder);
        bindSliders();
        onClick(R.id.height, () -> openDialog(DIALOG_HEIGHT, null));
        onClick(R.id.exact, () -> session.setQuick(false));
        onClick(R.id.quick, () -> session.setQuick(true));
        onClick(R.id.exact_detail, () -> session.setQuick(false));
        onClick(R.id.quick_detail, () -> {
            if (findViewById(R.id.quick).isEnabled()) session.setQuick(true);
        });
        onClick(R.id.leftovers_delete, () -> {
            findViewById(R.id.leftovers).setVisibility(View.GONE);
            exports.deleteLeftovers(this::measureLeftovers);
        });
        onClick(R.id.job_details, () -> {
            showTrace = !showTrace;
            render();
        });

        job = exports.state();
        if (state != null) showTrace = state.getBoolean("trace");
        render();
        if (state != null && state.getInt("dialog") != DIALOG_NONE) {
            openDialog(state.getInt("dialog"), state.getString("dialogText"));
        }
    }

    private void onClick(int id, Runnable action) {
        findViewById(id).setOnClickListener(v -> action.run());
    }

    @Override
    protected void onStart() {
        super.onStart();
        session.observe(this);
        exports.observe(this);
        measureLeftovers();
    }

    @Override
    protected void onStop() {
        session.unobserve(this);
        exports.unobserve(this);
        super.onStop();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean("trace", showTrace);
        out.putInt("dialog", openDialog);
        if (dialogInput != null) out.putString("dialogText", dialogInput.getText().toString());
    }

    @Override
    protected void onDestroy() {
        if (dialog != null) {
            dialog.setOnDismissListener(null);
            dialog.dismiss();
        }
        super.onDestroy();
    }

    // Window

    private void drawBehindSystemBars() {
        Window w = getWindow();
        boolean light = getResources().getBoolean(R.bool.light_bars);
        View root = findViewById(R.id.root);
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
            w.getAttributes().layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            if (Build.VERSION.SDK_INT < 35) w.setNavigationBarContrastEnforced(false);
            int bars = WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS;
            WindowInsetsController c = w.getDecorView().getWindowInsetsController();
            if (c != null) c.setSystemBarsAppearance(light ? bars : 0, bars);
        } else {
            int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
            if (light) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            w.getDecorView().setSystemUiVisibility(flags);
        }

        View tray = findViewById(R.id.tray);
        View bench = findViewById(R.id.bench_pane);
        View scroll = findViewById(R.id.scroll);
        View action = findViewById(R.id.action_tray);
        int[] trayPadding = padding(tray);
        int[] benchPadding = padding(bench);
        int[] scrollPadding = padding(scroll);
        int[] actionPadding = padding(action);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int left;
            int top;
            int right;
            int bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                Insets i = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                left = i.left;
                top = i.top;
                right = i.right;
                bottom = i.bottom;
            } else {
                left = insets.getSystemWindowInsetLeft();
                top = insets.getSystemWindowInsetTop();
                right = insets.getSystemWindowInsetRight();
                bottom = insets.getSystemWindowInsetBottom();
            }
            if (tray != null) {
                pad(tray, trayPadding, left, top, 0, bottom);
                pad(bench, benchPadding, 0, top, right, bottom);
            } else {
                pad(scroll, scrollPadding, left, top, right, 0);
                pad(action, actionPadding, left, 0, right, bottom);
            }
            return insets;
        });
    }

    private static int[] padding(@Nullable View v) {
        return v == null ? new int[4] : new int[] {v.getPaddingLeft(), v.getPaddingTop(),
                v.getPaddingRight(), v.getPaddingBottom()};
    }

    private static void pad(View v, int[] own, int left, int top, int right, int bottom) {
        v.setPadding(own[0] + left, own[1] + top, own[2] + right, own[3] + bottom);
    }

    // Choosing files

    private void pickMovie() {
        pick(PICK_MOVIE, new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                // Many file apps do not know that MKV is video.
                .putExtra(Intent.EXTRA_MIME_TYPES, new String[] {
                        "video/*", "application/x-matroska", "application/octet-stream"}));
    }

    private void pickSubtitles() {
        pick(PICK_SUBTITLES, new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true));
    }

    private void pickFolder() {
        pick(PICK_FOLDER, new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION));
    }

    private void pick(int request, Intent intent) {
        try {
            startActivityForResult(intent, request);
        } catch (ActivityNotFoundException e) {
            toast("This device has no app for choosing files.");
        }
    }

    @Override
    protected void onActivityResult(int request, int code, Intent data) {
        super.onActivityResult(request, code, data);
        if (code != RESULT_OK || data == null) return;
        switch (request) {
            case PICK_MOVIE -> {
                if (data.getData() != null) session.setMovie(data.getData());
            }
            case PICK_SUBTITLES -> {
                List<Uri> uris = new ArrayList<>();
                ClipData many = data.getClipData();
                for (int i = 0; many != null && i < many.getItemCount(); i++) uris.add(many.getItemAt(i).getUri());
                if (many == null && data.getData() != null) uris.add(data.getData());
                session.addSubtitles(uris);
            }
            case PICK_FOLDER -> {
                if (data.getData() != null) session.setFolder(data.getData());
            }
            default -> {}
        }
        render();
    }

    // Settings

    private void bindSliders() {
        slider(R.id.gap_slider, GAP_SLIDER_MAX_S - GAP_SLIDER_MIN_S,
                p -> session.setGapMs((p + GAP_SLIDER_MIN_S) * 1000));
        slider(R.id.padding_slider, PADDING_SLIDER_MAX, p -> session.setPaddingMs(p * 500));
        onClick(R.id.gap_less, () -> session.setGapMs(session.gapMs() - 1000));
        onClick(R.id.gap_more, () -> session.setGapMs(session.gapMs() + 1000));
        onClick(R.id.padding_less, () -> session.setPaddingMs(session.paddingMs() - 500));
        onClick(R.id.padding_more, () -> session.setPaddingMs(session.paddingMs() + 500));
        onClick(R.id.gap_value, () -> openDialog(DIALOG_GAP, null));
        onClick(R.id.padding_value, () -> openDialog(DIALOG_PADDING, null));
    }

    private void slider(int id, int max, LongConsumer change) {
        SeekBar bar = findViewById(id);
        bar.setMax(max);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar b, int progress, boolean fromUser) {
                if (fromUser) change.accept(progress);
            }

            @Override
            public void onStartTrackingTouch(SeekBar b) {}

            @Override
            public void onStopTrackingTouch(SeekBar b) {}
        });
    }

    // Dialogs, which reopen after the screen has turned

    private void openDialog(int which, @Nullable String text) {
        openDialog = which;
        switch (which) {
            case DIALOG_GAP -> numberDialog("Take out silences of at least", "seconds",
                    seconds(session.gapMs()), text, v -> session.setGapMs(Math.round(v * 1000)));
            case DIALOG_PADDING -> numberDialog("Keep before and after each line", "seconds",
                    seconds(session.paddingMs()), text, v -> session.setPaddingMs(Math.round(v * 1000)));
            case DIALOG_HEIGHT -> heightDialog();
            case DIALOG_CUSTOM_HEIGHT -> numberDialog("Picture height", "pixels",
                    String.valueOf(session.outputHeight()), text,
                    v -> session.setHeight((int) Math.max(144, Math.min(4320, Math.round(v)))));
            case DIALOG_DISCARD -> show(new AlertDialog.Builder(this)
                    .setTitle("Discard this export?")
                    .setMessage("The work done so far is deleted. Your movie is not touched.")
                    .setPositiveButton("Discard", (d, w) -> exports.clear())
                    .setNegativeButton("Keep", null));
            default -> openDialog = DIALOG_NONE;
        }
    }

    private void show(AlertDialog.Builder builder) {
        int which = openDialog;
        dialog = builder.create();
        dialog.setOnDismissListener(d -> {
            if (openDialog == which) {
                openDialog = DIALOG_NONE;
                dialog = null;
                dialogInput = null;
            }
        });
        dialog.show();
    }

    private interface NumberSet {
        void set(double value);
    }

    private void numberDialog(String title, String unit, String value, @Nullable String typed, NumberSet set) {
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        input.setText(typed != null ? typed : value);
        input.setContentDescription(title + ", in " + unit);
        input.selectAll();
        FrameLayout frame = new FrameLayout(this);
        frame.setPadding(dp(20), dp(8), dp(20), 0);
        frame.addView(input);
        dialogInput = input;
        show(new AlertDialog.Builder(this)
                .setTitle(title + " (" + unit + ")")
                .setView(frame)
                .setPositiveButton("Set", (d, w) -> {
                    try {
                        set.set(Double.parseDouble(input.getText().toString().trim().replace(',', '.')));
                    } catch (NumberFormatException e) {
                        toast("That is not a number.");
                    }
                })
                .setNegativeButton("Cancel", null));
        Window w = dialog == null ? null : dialog.getWindow();
        if (w != null) w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        input.requestFocus();
    }

    private void heightDialog() {
        MovieInfo info = session.info();
        List<Integer> heights = new ArrayList<>();
        List<String> names = new ArrayList<>();
        heights.add(0);
        names.add(info == null ? "Same as the movie" : "Same as the movie (" + info.height + ")");
        for (int h : new int[] {2160, 1440, 1080, 720, 576, 480, 360}) {
            if (info != null && h >= info.height) continue;
            heights.add(h);
            names.add(String.valueOf(h));
        }
        heights.add(-1);
        names.add("Other");
        int chosen = heights.indexOf(session.height());
        show(new AlertDialog.Builder(this)
                .setTitle("Picture height")
                .setSingleChoiceItems(names.toArray(new String[0]),
                        chosen < 0 ? heights.size() - 1 : chosen, (d, i) -> {
                            d.dismiss();
                            if (heights.get(i) < 0) openDialog(DIALOG_CUSTOM_HEIGHT, null);
                            else session.setHeight(heights.get(i));
                        })
                .setNegativeButton("Cancel", null));
    }

    // Exporting

    private void start() {
        if (!session.isReady()) return;
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            // The export runs either way; without this only its notification is missing.
            requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, 0);
        }
        film.clearTouch();
        readout.setText("");
        exports.start(session.newJob());
    }

    private void play(JobState done) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(Uri.parse(done.result), "video/mp4")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } catch (ActivityNotFoundException | SecurityException e) {
            toast("No player opened the movie. It is in " + done.spec.folderName + ".");
        }
    }

    private void measureLeftovers() {
        exports.measureLeftovers(bytes -> {
            findViewById(R.id.leftovers).setVisibility(bytes > 1_000_000 ? View.VISIBLE : View.GONE);
            text(R.id.leftovers_text, "Unfinished exports from before take up "
                    + ExportEngine.gigabytes(bytes) + ".");
        });
    }

    // Showing

    @Override
    public void onSessionChanged() {
        render();
    }

    @Override
    public void onExport(@Nullable JobState state) {
        boolean ended = job != null && state == null;
        job = state;
        if (ended) {
            showTrace = false;
            measureLeftovers();
        }
        render();
    }

    private void render() {
        boolean exporting = job != null;
        visible(R.id.job, exporting);
        visible(R.id.sources, !exporting);
        visible(R.id.settings, !exporting && session.info() != null && session.talk().length > 0);
        visible(R.id.action_tray, !exporting);
        if (exporting) {
            renderJob(job);
        } else {
            renderSources();
            renderSettings();
            renderFilm();
            renderPrimary();
        }
    }

    private void renderFilm() {
        CutPlan plan = session.plan();
        film.setVisibility(View.VISIBLE);
        readout.setVisibility(plan == null ? View.GONE : View.VISIBLE);
        if (plan == null) {
            film.showBlank();
            film.setContentDescription("");
            if (!session.hasMovie()) {
                result.setText("Cut the silence out of a movie");
                resultDetail.setText("Choose a movie and its subtitles. The film is laid out here, and "
                        + "you decide how much of the silence between the lines goes.");
            } else if (session.movieError().isEmpty()) {
                result.setText("Reading the movie");
                resultDetail.setText(session.movieName());
            } else {
                result.setText("This movie cannot be used");
                resultDetail.setText(session.movieError());
            }
            return;
        }
        film.showProgress(-1);
        film.show(plan, session.talk());
        if (session.talk().length == 0) {
            readout.setText("");
            readout.setVisibility(View.GONE);
        } else if (readout.getText().length() == 0) readout.setText(TOUCH_HINT);
        String before = duration(plan.sourceUs);
        List<Span> removed = plan.removed();
        if (session.talk().length == 0) {
            result.setText(before + " of film");
            resultDetail.setText(session.subtitles().isEmpty()
                    ? "Add subtitles to see where the silences are."
                    : "Waiting for subtitles that can be read.");
        } else if (plan.isEmpty()) {
            result.setText("These subtitles do not fit");
            resultDetail.setText("All of their lines lie after the end of the movie.");
        } else if (removed.isEmpty()) {
            result.setText("Nothing to take out");
            resultDetail.setText("No silence in this movie lasts " + seconds(session.gapMs())
                    + " s or more. Try a shorter one.");
        } else {
            result.setText(before + " becomes " + duration(plan.outputUs()));
            resultDetail.setText((session.isQuick() ? "About " : "") + removed.size()
                    + (removed.size() == 1 ? " silence" : " silences") + " taken out, "
                    + duration(plan.sourceUs - plan.outputUs()) + " in all. The new movie takes about "
                    + ExportEngine.gigabytes(session.estimatedSize()) + ".");
        }
        film.setContentDescription("The movie as film. " + result.getText() + ". " + resultDetail.getText());
    }

    private void showTouched(long timeUs) {
        CutPlan plan = job != null ? job.plan : session.plan();
        if (plan == null) return;
        int i = plan.indexAt(timeUs);
        boolean kept = i >= 0 && timeUs < plan.kept.get(i).endUs;
        String spoken = session.spokenAt(timeUs);
        readout.setVisibility(View.VISIBLE);
        readout.setText(ExportEngine.clock(timeUs) + (kept ? ", kept" : ", taken out")
                + (spoken.isEmpty() ? "" : "\n" + spoken));
    }

    private void renderSources() {
        boolean hasMovie = session.hasMovie();
        MovieInfo info = session.info();
        button(R.id.choose_movie, hasMovie ? "Change" : "Choose");
        text(R.id.movie_name, session.movieName());
        text(R.id.movie_detail, !hasMovie ? "" : info != null
                ? duration(info.durationUs) + ", " + info.width + " × " + info.height + ", "
                        + ExportEngine.gigabytes(info.fileSize)
                : session.movieError().isEmpty() ? "Reading" : session.movieError());
        error(R.id.movie_detail, !session.movieError().isEmpty());

        renderSubtitles();
        renderSounds(info);
        visible(R.id.sound_row, info != null);
        visible(R.id.sound_list, info != null);

        button(R.id.choose_folder, session.hasFolder() ? "Change" : "Choose");
        text(R.id.folder_name, session.folderName());
    }

    private void renderSubtitles() {
        List<Session.Subtitle> subtitles = session.subtitles();
        MovieInfo info = session.info();
        visible(R.id.subtitles_hint, subtitles.isEmpty());
        StringBuilder signature = new StringBuilder().append(info == null ? 0 : info.durationUs);
        for (Session.Subtitle s : subtitles) {
            signature.append('|').append(s.uri).append(s.error).append(s.cues == null ? -1 : s.cues.size());
        }
        LinearLayout list = findViewById(R.id.subtitles_list);
        if (signature.toString().equals(shownSubtitles) && list.getChildCount() == subtitles.size()) return;
        shownSubtitles = signature.toString();
        list.removeAllViews();
        for (Session.Subtitle s : subtitles) {
            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(dp(56));
            row.setPadding(0, dp(4), 0, dp(4));
            LinearLayout words = new LinearLayout(this);
            words.setOrientation(LinearLayout.VERTICAL);
            words.addView(label(s.name, R.style.Text));
            String detail = "Reading";
            boolean bad = !s.error.isEmpty();
            if (bad) {
                detail = s.error;
            } else if (s.cues != null) {
                detail = String.format(Locale.ENGLISH, "%,d lines, %s", s.cues.size(), s.encoding);
                int past = info == null ? 0 : Srt.countPastEnd(s.cues, info.durationUs);
                if (past > 0) {
                    bad = past > 5;
                    detail += ". " + past + (past == 1 ? " lies" : " lie") + " after the end of the movie"
                            + (bad ? ". Do they belong together?" : "");
                }
            }
            TextView second = label(detail, R.style.Text_Soft);
            if (bad) second.setTextColor(getColor(R.color.danger));
            words.addView(second);
            row.addView(words, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            ImageButton remove = new ImageButton(this, null, 0, R.style.Step);
            remove.setImageResource(R.drawable.ic_close);
            remove.setContentDescription("Remove " + s.name);
            remove.setOnClickListener(v -> session.removeSubtitle(s));
            row.addView(remove, new LinearLayout.LayoutParams(dp(48), dp(48)));
            list.addView(row);
        }
    }

    private void renderSounds(@Nullable MovieInfo info) {
        LinearLayout list = findViewById(R.id.sound_list);
        String hint = "";
        if (info != null) {
            boolean any = false;
            for (MovieInfo.Sound s : info.sounds) any |= session.isKept(s);
            hint = info.sounds.isEmpty() ? "This movie has no sound."
                    : any ? "" : "The new movie will have no sound.";
        }
        text(R.id.sound_hint, hint);
        String signature = session.movieName() + (info == null ? "" : info.sounds.hashCode());
        if (signature.equals(shownSounds)) return;
        shownSounds = signature;
        list.removeAllViews();
        if (info == null) return;
        for (MovieInfo.Sound s : info.sounds) {
            CheckBox box = new CheckBox(this, null, android.R.attr.checkboxStyle, 0);
            box.setTextAppearance(R.style.Text);
            box.setTypeface(getResources().getFont(R.font.barlow));
            box.setButtonTintList(android.content.res.ColorStateList.valueOf(getColor(R.color.ink)));
            box.setMinHeight(dp(48));
            box.setPadding(dp(4), 0, 0, 0);
            box.setText(s.description + switch (s.handling) {
                case KEPT_UNDECODED -> ". This device cannot play it, but it is kept for players that can";
                case UNUSABLE -> ". Cannot be used on this device";
                default -> "";
            });
            box.setEnabled(s.handling != MovieInfo.Handling.UNUSABLE);
            box.setChecked(session.isKept(s));
            box.setOnCheckedChangeListener((b, on) -> session.setKept(s.track, on));
            list.addView(box);
        }
    }

    private void renderSettings() {
        MovieInfo info = session.info();
        button(R.id.gap_value, seconds(session.gapMs()) + " s");
        button(R.id.padding_value, seconds(session.paddingMs()) + " s");
        progress(R.id.gap_slider, (int) Math.round(session.gapMs() / 1000.0) - GAP_SLIDER_MIN_S);
        SeekBar padding = findViewById(R.id.padding_slider);
        int most = (int) Math.min(PADDING_SLIDER_MAX, session.maxPaddingMs() / 500);
        if (padding.getMax() != most) padding.setMax(most);
        progress(R.id.padding_slider, (int) (session.paddingMs() / 500));
        findViewById(R.id.padding_less).setEnabled(session.paddingMs() > 0);
        findViewById(R.id.padding_more).setEnabled(session.paddingMs() < session.maxPaddingMs());

        boolean canCopy = info == null || info.canCopyPicture;
        RadioButton exact = findViewById(R.id.exact);
        RadioButton quick = findViewById(R.id.quick);
        quick.setEnabled(canCopy);
        exact.setChecked(!session.isQuick());
        quick.setChecked(session.isQuick());
        String text = "Copies the original picture, in a few minutes. A cut has to end at a keyframe, so ";
        if (!canCopy) {
            text = "Not possible with this movie. It needs an indexed file with H.264 or HEVC picture.";
        } else if (info != null && session.talk().length > 0) {
            long extra = session.quickExtraUs();
            text += extra < 1_000_000 ? "a little more silence stays in."
                    : "about " + duration(extra) + " more silence stays in.";
        } else {
            text += "some more silence stays in.";
        }
        text(R.id.quick_detail, text);
        visible(R.id.height, !session.isQuick());
        button(R.id.height, "Height " + (session.outputHeight() > 0 ? session.outputHeight() : ""));
    }

    private void renderPrimary() {
        String hint = "";
        String label;
        boolean enabled = true;
        if (!session.hasMovie() || !session.movieError().isEmpty()) {
            label = "Choose movie";
            primaryAction = this::pickMovie;
        } else if (session.subtitles().isEmpty()) {
            label = "Add subtitles";
            primaryAction = this::pickSubtitles;
        } else if (!session.hasFolder()) {
            label = "Choose folder";
            primaryAction = this::pickFolder;
            hint = "Where should the new movie go?";
        } else {
            label = "Cut and save";
            primaryAction = this::start;
            enabled = session.isReady();
            hint = enabled ? "Saves to " + session.folderName() : blocked();
        }
        primary.setText(label);
        primary.setEnabled(enabled);
        text(R.id.action_hint, hint);
        findViewById(R.id.action_hint).setVisibility(View.VISIBLE);
    }

    private String blocked() {
        for (Session.Subtitle s : session.subtitles()) {
            if (!s.error.isEmpty()) return "Remove the subtitles that cannot be read.";
        }
        return session.info() == null ? "Reading the movie" : "Reading the subtitles";
    }

    private void renderJob(JobState j) {
        boolean hasPlan = j.plan != null;
        film.setVisibility(hasPlan ? View.VISIBLE : View.GONE);
        if (hasPlan) {
            film.show(j.plan, session.talk());
            film.showProgress(j.status == JobState.Status.DONE ? -1 : j.fraction);
            if (TOUCH_HINT.contentEquals(readout.getText())) readout.setText("");
        }
        // Beside the tray the film fills its pane, and must not change size when it is touched.
        boolean filling = findViewById(R.id.tray) != null;
        readout.setVisibility(readout.getText().length() > 0 ? View.VISIBLE
                : filling ? View.INVISIBLE : View.GONE);
        int percent = (int) (j.fraction * 100);
        text(R.id.job_name, j.spec.movieName);
        text(R.id.job_message, "");
        text(R.id.job_note, "");
        Button first = findViewById(R.id.job_primary);
        Button second = findViewById(R.id.job_secondary);
        first.setVisibility(View.VISIBLE);
        boolean traceable = !j.details.isEmpty() && j.status != JobState.Status.DONE;
        switch (j.status) {
            case RUNNING -> {
                result.setText(percent + "% done");
                resultDetail.setText(j.message + (j.secondsLeft < 0 ? "" : ". " + left(j.secondsLeft)));
                text(R.id.job_message, "You can use other apps or turn the screen off. "
                        + "The export goes on, and a notification shows how far it is.");
                text(R.id.job_note, "Saving to " + j.spec.folderName);
                first.setVisibility(View.GONE);
                second.setText("Stop");
                second.setOnClickListener(v -> exports.stop());
            }
            case STOPPED, FAILED -> {
                result.setText("Stopped at " + percent + "%");
                resultDetail.setText(j.message);
                first.setText("Continue");
                first.setOnClickListener(v -> exports.resume());
                second.setText("Discard");
                second.setOnClickListener(v -> openDialog(DIALOG_DISCARD, null));
            }
            case DONE -> {
                result.setText(hasPlan ? duration(j.plan.sourceUs) + " became " + duration(j.plan.outputUs())
                        : "Finished");
                resultDetail.setText("Saved to " + j.spec.folderName + ".");
                first.setText("Play");
                first.setOnClickListener(v -> play(j));
                second.setText("Start another");
                second.setOnClickListener(v -> {
                    readout.setText("");
                    exports.clear();
                });
            }
        }
        film.setContentDescription("The movie as film. " + result.getText() + ". " + resultDetail.getText());
        visible(R.id.job_details, traceable);
        visible(R.id.job_trace, traceable && showTrace);
        button(R.id.job_details, showTrace ? "Hide details" : "Details");
        text(R.id.job_trace, traceable && showTrace ? j.details : "");

        String files = String.join("\n", j.files);
        if (files.equals(shownFiles)) return;
        shownFiles = files;
        LinearLayout list = findViewById(R.id.job_files);
        list.removeAllViews();
        for (String name : j.files) {
            TextView t = label(name, R.style.Text);
            t.setPadding(0, dp(4), 0, dp(4));
            t.setTextIsSelectable(true);
            list.addView(t);
        }
    }

    // Small things

    private TextView label(String text, int style) {
        TextView t = new TextView(this, null, 0, style);
        t.setText(text);
        return t;
    }

    /** Sets text only when it changed, and hides the view when there is none. */
    private void text(int id, String text) {
        TextView t = findViewById(id);
        if (!text.contentEquals(t.getText())) t.setText(text);
        t.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void button(int id, String text) {
        Button b = findViewById(id);
        if (!text.contentEquals(b.getText())) b.setText(text);
    }

    private void error(int id, boolean bad) {
        ((TextView) findViewById(id)).setTextColor(getColor(bad ? R.color.danger : R.color.ink_soft));
    }

    private void progress(int id, int value) {
        SeekBar b = findViewById(id);
        int v = Math.max(0, Math.min(b.getMax(), value));
        if (b.getProgress() != v) b.setProgress(v);
    }

    private void visible(int id, boolean visible) {
        findViewById(id).setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    private int dp(int n) {
        return Math.round(n * getResources().getDisplayMetrics().density);
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show();
    }

    static String seconds(long ms) {
        return ms % 1000 == 0 ? String.valueOf(ms / 1000) : String.format(Locale.ENGLISH, "%.1f", ms / 1000.0);
    }

    /** "1 h 52 min", "48 min", "4 min 20 s" or "35 s", which never breaks across lines. */
    static String duration(long us) {
        long s = Math.round(us / 1e6);
        long m = Math.round(s / 60.0);
        String text;
        if (s < 60) text = s + " s";
        else if (s < 600) text = s / 60 + " min" + (s % 60 == 0 ? "" : " " + s % 60 + " s");
        else if (m < 60) text = m + " min";
        else text = m / 60 + " h" + (m % 60 == 0 ? "" : " " + m % 60 + " min");
        return text.replace(' ', '\u00A0');
    }

    static String left(long seconds) {
        if (seconds < 60) return "Less than a minute left";
        long m = Math.round(seconds / 60.0);
        if (m < 60) return "About " + m + (m == 1 ? " minute left" : " minutes left");
        return "About " + m / 60 + " h " + m % 60 + " min left";
    }
}
