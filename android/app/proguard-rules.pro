# Add project specific ProGuard rules here.
# Keep kotlinx.serialization generated serializers (R8 keeps them via the
# @Serializable plugin metadata, but explicit keeps avoid surprises).
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
