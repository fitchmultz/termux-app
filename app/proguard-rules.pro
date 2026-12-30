-dontobfuscate

# ReportActivity restores this Serializable extra across Bundle / file persistence.
-keep,allowoptimization class com.termux.shared.models.ReportInfo {
    <fields>;
}
