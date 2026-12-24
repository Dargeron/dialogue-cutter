package org.dialoguecutter.job;

import androidx.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;
import org.dialoguecutter.cut.CutPlan;
import org.dialoguecutter.cut.Span;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Where an export stands. Immutable, so that any thread can read it. */
public final class JobState {
    public enum Status {
        RUNNING,
        /** Stopped by the user or by Android; can continue. */
        STOPPED,
        /** Stopped by an error; can be tried again. */
        FAILED,
        DONE
    }

    public final JobSpec spec;
    public final Status status;
    /** What is being done now, or what went wrong, in words for the user. */
    public final String message;
    /** Technical details of a failure, or "". */
    public final String details;
    /** Overall progress from 0 to 1. */
    public final double fraction;
    /** Estimated time left, or -1. */
    public final long secondsLeft;
    /** What is kept, once that is known. */
    @Nullable public final CutPlan plan;
    /** Names of the finished files. */
    public final List<String> files;
    /** The finished movie, or "". */
    public final String result;

    private JobState(Builder b) {
        spec = b.spec;
        status = b.status;
        message = b.message;
        details = b.details;
        fraction = b.fraction;
        secondsLeft = b.secondsLeft;
        plan = b.plan;
        files = b.files;
        result = b.result;
    }

    public Builder change() {
        Builder b = new Builder(spec);
        b.status = status;
        b.message = message;
        b.details = details;
        b.fraction = fraction;
        b.secondsLeft = secondsLeft;
        b.plan = plan;
        b.files = files;
        b.result = result;
        return b;
    }

    public static final class Builder {
        private final JobSpec spec;
        private Status status = Status.RUNNING;
        private String message = "";
        private String details = "";
        private double fraction;
        private long secondsLeft = -1;
        @Nullable private CutPlan plan;
        private List<String> files = new ArrayList<>();
        private String result = "";

        public Builder(JobSpec spec) {
            this.spec = spec;
        }

        public Builder status(Status s) {
            status = s;
            return this;
        }

        public Builder message(String m) {
            message = m;
            return this;
        }

        public Builder details(String d) {
            details = d;
            return this;
        }

        public Builder progress(double f, long left) {
            fraction = f;
            secondsLeft = left;
            return this;
        }

        public Builder plan(CutPlan p) {
            plan = p;
            return this;
        }

        public Builder result(List<String> names, String movie) {
            files = new ArrayList<>(names);
            result = movie;
            return this;
        }

        public JobState build() {
            return new JobState(this);
        }
    }

    JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject()
                .put("spec", spec.toJson())
                .put("status", status.name())
                .put("message", message)
                .put("details", details)
                .put("fraction", fraction)
                .put("files", new JSONArray(files))
                .put("result", result);
        if (plan != null) o.put("plan", planToJson(plan));
        return o;
    }

    static JobState fromJson(JSONObject o) throws JSONException {
        List<String> files = new ArrayList<>();
        JSONArray names = o.getJSONArray("files");
        for (int i = 0; i < names.length(); i++) files.add(names.getString(i));
        Builder b = new Builder(JobSpec.fromJson(o.getJSONObject("spec")))
                .status(Status.valueOf(o.getString("status")))
                .message(o.getString("message"))
                .details(o.getString("details"))
                .progress(o.getDouble("fraction"), -1)
                .result(files, o.getString("result"));
        if (o.has("plan")) b.plan(planFromJson(o.getJSONObject("plan")));
        return b.build();
    }

    static JSONObject planToJson(CutPlan plan) throws JSONException {
        JSONArray times = new JSONArray();
        for (Span s : plan.kept) times.put(s.startUs).put(s.endUs);
        return new JSONObject().put("source", plan.sourceUs).put("kept", times);
    }

    static CutPlan planFromJson(JSONObject o) throws JSONException {
        JSONArray times = o.getJSONArray("kept");
        List<Span> kept = new ArrayList<>();
        for (int i = 0; i < times.length(); i += 2) {
            kept.add(new Span(times.getLong(i), times.getLong(i + 1)));
        }
        return new CutPlan(kept, o.getLong("source"));
    }
}
