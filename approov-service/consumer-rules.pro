# Consumer rules of the Approov package for OkHttp

# Tink is bundled relocated under io.approov.util.okhttp and is otherwise left
# for R8 to shrink: no rule keeps its classes. This is Tink's own
# META-INF/proguard/protobuf.pro restated for the relocated package (the
# original names the package before relocation). It only keeps fields of
# protobuf messages that are already live, so it retains nothing on its own.
-keepclassmembers class * extends io.approov.util.okhttp.tink.shaded.protobuf.GeneratedMessageLite {
  <fields>;
}
