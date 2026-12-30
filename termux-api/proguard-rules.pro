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
