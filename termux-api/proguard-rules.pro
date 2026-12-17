# AAPT generates entry points for the merged manifest (including nested services,
# activities, the provider and receivers). CLI api_method strings dispatch through
# direct calls, not class names. Retain the handler entry points for release audits.
-keep,allowoptimization class com.termux.api.apis.*API {
    public static void onReceive*(...);
}

# Settings XML names fragments by class; FragmentManager also recreates the
# dialog sheet and root settings fragment through their public constructors.
-keep,allowoptimization class com.termux.api.** extends androidx.fragment.app.Fragment {
    public <init>();
}

# ReportActivity restores this Serializable extra. Command output is written
# explicitly with JsonWriter / org.json; no reflective Gson models are involved.
-keep,allowoptimization class com.termux.shared.models.ReportInfo {
    <fields>;
}
